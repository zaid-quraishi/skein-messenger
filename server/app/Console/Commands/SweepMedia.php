<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\EventLog;
use Illuminate\Console\Command;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Throwable;

class SweepMedia extends Command
{
    protected $signature = 'skein:sweep-media';

    protected $description = 'Collect expired unbound attachments and files no attachment row references';

    private const REAPER_GRACE_SECONDS = 3600;

    private const BATCH = 500;

    public function handle(): int
    {
        [$rows, $rowBytes] = $this->collectUnbound();
        [$files, $fileBytes] = $this->reapUnreferenced();

        $bytes = $rowBytes + $fileBytes;

        EventLog::write('media.swept', [
            'orphan_rows' => $rows,
            'orphan_files' => $files,
            'bytes_freed' => $bytes,
        ]);

        $this->line(sprintf('orphan_rows=%d orphan_files=%d bytes_freed=%d', $rows, $files, $bytes));

        return self::SUCCESS;
    }

    /** @return array{int, int} */
    private function collectUnbound(): array
    {
        $disk = $this->disk();
        $ttl = (string) config('skein.media.orphan_ttl');
        $batch = self::BATCH;
        $rows = 0;
        $bytes = 0;

        while (($eligible = DB::select(<<<SQL
            SELECT id FROM attachments
             WHERE message_id IS NULL
               AND created_at < now() - CAST(:ttl AS interval)
             ORDER BY id
             LIMIT {$batch}
        SQL, ['ttl' => $ttl])) !== []) {
            foreach ($eligible as $candidate) {
                // `RETURNING` rather than the keys read a moment ago: the sweep unlinks
                // exactly what this statement removed, and unlinks nothing at all when a bind
                // won the row between the two.
                $collected = DB::selectOne(<<<'SQL'
                    DELETE FROM attachments
                     WHERE id = :id AND message_id IS NULL
                    RETURNING storage_key, thumb_key
                SQL, ['id' => $candidate->id]);

                if ($collected === null) {
                    continue;
                }

                $rows++;
                $bytes += $this->unlink($disk, $collected->storage_key)
                    + $this->unlink($disk, $collected->thumb_key);
            }
        }

        return [$rows, $bytes];
    }

    /** @return array{int, int} */
    private function reapUnreferenced(): array
    {
        $disk = $this->disk();
        $onDisk = [...$disk->allFiles('att'), ...$disk->allFiles('link')];

        $live = array_fill_keys(array_map(
            static fn (object $row): string => (string) $row->key,
            DB::select(<<<'SQL'
                SELECT storage_key AS key FROM attachments     WHERE storage_key IS NOT NULL
                UNION
                SELECT thumb_key   AS key FROM attachments     WHERE thumb_key   IS NOT NULL
                UNION
                SELECT image_key   AS key FROM link_previews   WHERE image_key   IS NOT NULL
            SQL),
        ), true);

        $floor = now()->getTimestamp() - self::REAPER_GRACE_SECONDS;
        $files = 0;
        $bytes = 0;

        foreach ($onDisk as $key) {
            if (isset($live[$key])) {
                continue;
            }

            try {
                if ($disk->lastModified($key) >= $floor) {
                    continue;
                }

                $size = $disk->size($key);
                $disk->delete($key);
            } catch (Throwable) {
                // The eviction sweep unlinks on its own schedule and the two overlap by
                // construction (hourly against daily).
                continue;
            }

            $files++;
            $bytes += $size;
        }

        return [$files, $bytes];
    }

    /**
     * Bytes reclaimed by removing one key, and zero for a key that is null, already absent, or
     * still named by a row this sweep did not collect.
     *
     * That last clause is the one thing shared bytes cost this command.
     */
    private function unlink(Filesystem $disk, ?string $key): int
    {
        if ($key === null || $this->stillNamed($key)) {
            return 0;
        }

        try {
            $size = $disk->size($key);
        } catch (Throwable) {
            return 0;
        }

        $disk->delete($key);

        return $size;
    }

    /** Does any surviving attachment row still reference this file, in either role? */
    private function stillNamed(string $key): bool
    {
        return (bool) DB::scalar(<<<'SQL'
            SELECT EXISTS (
                SELECT 1 FROM attachments
                 WHERE storage_key = :key OR thumb_key = :key)
        SQL, ['key' => $key]);
    }

    private function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
