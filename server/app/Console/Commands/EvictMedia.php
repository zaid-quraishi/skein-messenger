<?php

declare(strict_types=1);

namespace App\Console\Commands;

use App\Support\EventLog;
use Illuminate\Console\Command;
use Illuminate\Contracts\Filesystem\Filesystem;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;

class EvictMedia extends Command
{
    protected $signature = 'skein:evict-media';

    protected $description = 'Reclaim stored originals down to the low water when the storage budget is exceeded';

    private const MARK_EVICTED = <<<'SQL'
        UPDATE attachments
           SET storage_key = NULL, evicted_at = now()
         WHERE storage_key = :key
        RETURNING id
    SQL;

    private const MARK_DESTROYED = <<<'SQL'
        UPDATE attachments
           SET storage_key = NULL, thumb_key = NULL, evicted_at = now()
         WHERE storage_key = :key
           AND NOT EXISTS (
                SELECT 1
                  FROM attachments b
                  JOIN messages m ON m.id = b.message_id
                 WHERE b.storage_key = :key AND m.deleted_at IS NULL)
        RETURNING id
    SQL;

    /** Rows per tombstone batch. Bounds memory without one query per row. */
    private const BATCH = 500;

    public function handle(): int
    {
        $high = (int) config('skein.media.budget_bytes');
        $low = (int) config('skein.media.low_water_bytes');

        $used = $this->liveBytes();
        $freed = 0;
        $count = 0;

        EventLog::write('media.evict.started', ['used_bytes' => $used, 'high_water' => $high]);

        while (($batch = $this->tombstoned()) !== []) {
            // Once per FILE, not once per row.
            $seen = [];

            foreach ($batch as $row) {
                $key = (string) $row->storage_key;

                if (isset($seen[$key])) {
                    continue;
                }

                $seen[$key] = true;

                $used -= (int) $row->size;

                if ($this->reclaim($row, destroy: true)) {
                    $freed += (int) $row->size;
                    $count++;
                }
            }
        }

        if ($used < $high) {
            EventLog::write('media.evict.skipped', ['used_bytes' => $used, 'high_water' => $high]);
        } else {
            // Hysteresis: `>= $low`, not `>= $high`. Stopping the moment the total falls back
            // under 30 GB makes the next hour's sweep run again immediately -- one file an
            // hour, forever.
            while ($used >= $low && ($row = $this->oldestLive()) !== null) {
                $used -= (int) $row->size;

                if ($this->reclaim($row, destroy: false)) {
                    $freed += (int) $row->size;
                    $count++;
                }
            }
        }

        /*
         * `attachments` counts RECLAMATIONS -- one per storage key, so it is also the number
         * of files unlinked and the number that `bytes_freed` was accumulated over. It is not
         * the number of rows marked, which may be larger and which the per-reclamation lines
         * carry in full. Keeping the two figures on the same footing is what lets this line be
         * reconciled against the disk; a row count could not be.
         */
        EventLog::write('media.evicted', [
            'attachments' => $count,
            'bytes_freed' => $freed,
            'used_bytes' => $used,
            'high_water' => $high,
            'low_water' => $low,
        ]);

        $this->line(sprintf(
            'attachments=%d bytes_freed=%d used_bytes=%d high_water=%d low_water=%d',
            $count, $freed, $used, $high, $low,
        ));

        return self::SUCCESS;
    }

    private function liveBytes(): int
    {
        return (int) DB::scalar(<<<'SQL'
            SELECT coalesce(sum(size), 0)
              FROM (SELECT storage_key, max(size) AS size
                      FROM attachments
                     WHERE storage_key IS NOT NULL
                  GROUP BY storage_key) t
        SQL);
    }

    /**
     * Live originals whose message is a tombstone. Read-only and outside every write
     * transaction -- see the lock-order note on the class.
     *
     * @return list<object>
     */
    private function tombstoned(): array
    {
        // `LIMIT` is interpolated, not bound: PDO sends every parameter as text and Postgres
        // refuses `LIMIT $1` typed that way. `self::BATCH` is a private int constant, so there
        // is nothing here to inject.
        $batch = self::BATCH;

        return DB::select(<<<SQL
            SELECT a.id, a.kind, a.size, a.storage_key, a.thumb_key,
                   EXTRACT(EPOCH FROM now() - a.created_at)::bigint AS age_seconds
              FROM attachments a
              JOIN messages m ON m.id = a.message_id
             WHERE a.storage_key IS NOT NULL
               AND m.deleted_at IS NOT NULL
               AND NOT EXISTS (
                    SELECT 1
                      FROM attachments b
                      JOIN messages lm ON lm.id = b.message_id
                     WHERE b.storage_key = a.storage_key AND lm.deleted_at IS NULL)
             ORDER BY a.created_at ASC, a.id ASC
             LIMIT {$batch}
        SQL);
    }

    /**
     * The oldest live original, re-read on every iteration so the sweep is resumable at any row
     * boundary and picks up what a concurrent writer did.
     *
     * `ORDER BY created_at ASC, id ASC` -- oldest first, full stop. No per-kind weighting, no
     * size-aware scoring, no cost-per-byte heuristic: a size-aware policy frees more per
     * delete, but oldest-first is predictable and predictable is worth more here. Voice notes
     * get no protection; they are the smallest thing on disk, so oldest-first reaches them last
     * without a rule saying so, and a rule saying so would be a rule to maintain forever.
     */
    private function oldestLive(): ?object
    {
        return DB::selectOne(<<<'SQL'
            SELECT id, kind, size, storage_key,
                   EXTRACT(EPOCH FROM now() - created_at)::bigint AS age_seconds
              FROM attachments
             WHERE storage_key IS NOT NULL
             ORDER BY created_at ASC, id ASC
             LIMIT 1
        SQL);
    }

    /** One FILE, one transaction, then one unlink. */
    private function reclaim(object $row, bool $destroy): bool
    {
        $marked = DB::select(
            $destroy ? self::MARK_DESTROYED : self::MARK_EVICTED,
            ['key' => (string) $row->storage_key],
        );

        if ($marked === []) {
            return false;
        }

        // AFTER the commit. Never before.
        $disk = $this->disk();
        $disk->delete((string) $row->storage_key);

        if ($destroy && $row->thumb_key !== null) {
            $disk->delete((string) $row->thumb_key);
        }

        // The line that makes "where did my photograph go" answerable a month later. No body,
        // no caption, no preview, no storage key, no file content -- ids, a kind, a size and
        // an age.
        EventLog::write('media.evict.reclaimed', [
            'attachment_id' => (int) $row->id,
            'attachment_ids' => array_map(static fn (object $marked): int => (int) $marked->id, $marked),
            'kind' => $row->kind,
            'size' => (int) $row->size,
            'age_seconds' => (int) $row->age_seconds,
            'phase' => $destroy ? 'deleted' : 'budget',
        ]);

        return true;
    }

    private function disk(): Filesystem
    {
        return Storage::disk((string) config('skein.media.disk'));
    }
}
