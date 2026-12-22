<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Support\EventLog;
use Illuminate\Support\Facades\DB;
use Throwable;

final class SweepExpired
{
    private const BATCH = 500;

    public function __construct(private readonly DeleteMessage $delete) {}

    /** @return array{due: int, swept: int, skipped: int, failed: int} */
    public function handle(): array
    {
        /*
         * The worklist IS the table (the migration's note): every row is a live message
         * awaiting expiry, because the tombstone transaction — manual and sweep alike —
         * deletes the row. The `deleted_at` join is a belt for a row that outlived an
         * invariant, not the mechanism.
         */
        $due = DB::select(<<<'SQL'
            SELECT e.message_id
              FROM message_expiries e
              JOIN messages m ON m.id = e.message_id
             WHERE e.expires_at <= now()
               AND m.deleted_at IS NULL
             ORDER BY e.expires_at ASC
             LIMIT :batch
        SQL, ['batch' => self::BATCH]);

        $swept = 0;
        $skipped = 0;
        $failed = 0;

        foreach ($due as $row) {
            try {
                $this->delete->expire((int) $row->message_id) === null
                    ? $skipped++
                    : $swept++;
            } catch (Throwable $e) {
                /* One row's failure is one row's failure. */
                $failed++;

                EventLog::critical('disappear.sweep_failed', [
                    'message_id' => (int) $row->message_id,
                    'error' => $e->getMessage(),
                ]);
            }
        }

        return ['due' => count($due), 'swept' => $swept, 'skipped' => $skipped, 'failed' => $failed];
    }
}
