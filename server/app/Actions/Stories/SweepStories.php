<?php

declare(strict_types=1);

namespace App\Actions\Stories;

use App\Support\EventLog;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Throwable;

final class SweepStories
{
    private const BATCH = 500;

    /** @return array{due: int, swept: int, files: int, failed_files: int} */
    public function handle(): array
    {
        $due = DB::select(<<<'SQL'
            SELECT id, storage_key FROM stories
             WHERE expires_at <= now()
             ORDER BY expires_at ASC
             LIMIT :batch
        SQL, ['batch' => self::BATCH]);

        $swept = 0;
        $keys = [];

        foreach ($due as $row) {
            // Views go by CASCADE; per-row so one failure never holds the batch.
            $swept += DB::delete('DELETE FROM stories WHERE id = :id', ['id' => (int) $row->id]);

            if ($row->storage_key !== null) {
                $keys[] = (string) $row->storage_key;
            }
        }

        [$files, $failed] = $this->unlink($keys);

        // The orphan pass: files under stories/ that no surviving row names — the
        // crash-between-commit-and-unlink window, closed on the next run.
        $named = array_flip(array_map(
            static fn (object $r): string => (string) $r->storage_key,
            DB::select('SELECT storage_key FROM stories WHERE storage_key IS NOT NULL'),
        ));

        $orphans = [];

        foreach (self::disk()->allFiles('stories') as $file) {
            if (isset($named[$file])) {
                continue;
            }

            /*
             * The GRACE WINDOW: `PostStory` writes the file before its row, so a sweep running
             * concurrently with a post would see a young unnamed file and delete it out from
             * under the INSERT — a story born already 404ing. An hour of grace closes that race
             * completely (a post's file-to-row gap is milliseconds) while still reclaiming
             * every genuine orphan on a later run.
             */
            try {
                if ((time() - (int) self::disk()->lastModified($file)) < 3_600) {
                    continue;
                }
            } catch (Throwable) {
                continue;
            }

            $orphans[] = $file;
        }

        [$orphanFiles, $orphanFailed] = $this->unlink($orphans);

        return [
            'due' => count($due),
            'swept' => $swept,
            'files' => $files + $orphanFiles,
            'failed_files' => $failed + $orphanFailed,
        ];
    }

    /**
     * @param  list<string>  $keys
     * @return array{int, int}
     */
    private function unlink(array $keys): array
    {
        $ok = 0;
        $failed = 0;

        foreach ($keys as $key) {
            try {
                /*
                 * The BOOLEAN is the failure signal: every disk is configured `'throw' =>
                 * false`, so a failed unlink RETURNS false rather than throwing, and a
                 * catch-only version of this loop could never log and never fail the command.
                 * The catch stays as the belt for a disk configured otherwise.
                 */
                if (self::disk()->delete($key) === false) {
                    $failed++;

                    EventLog::critical('stories.sweep_unlink_failed', ['key' => $key, 'error' => 'delete returned false']);

                    continue;
                }

                $ok++;
            } catch (Throwable $e) {
                $failed++;

                EventLog::critical('stories.sweep_unlink_failed', ['key' => $key, 'error' => $e->getMessage()]);
            }
        }

        return [$ok, $failed];
    }

    private static function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
