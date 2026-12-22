<?php

declare(strict_types=1);

namespace App\Actions\Users;

use App\Actions\Messaging\DeleteMessage;
use App\Jobs\EraseSavedMessages;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;
use Throwable;

/**
 * The Saved Messages erasure, redesigned as a scheduled, idempotent sweep, `SweepExpired`'s
 * exact shape and for its exact reasons.
 *
 * `EraseSavedMessages` erased a whole account's history in one run: `$tries = 3`, the default
 * 60s worker timeout, dispatched from one after-commit callback.
 */
final class SweepSavedMessages
{
    private const BATCH = 500;

    public function __construct(private readonly DeleteMessage $delete) {}

    /** @return array{due: int, swept: int, skipped: int, failed: int} */
    public function handle(?int $onlyUserId = null): array
    {
        /*
         * The self-DM join (`c.dm_lo_user_id = c.dm_hi_user_id`) is
         * `FindOrCreateDirectConversation`'s own degenerate-pair shape for Saved Messages --
         * the same predicate the original job's lookup used, applied here as a join rather
         * than a per-user query so one statement finds every due message across every deleted
         * account at once. `u.deleted_at IS NOT NULL` is the whole membership test: no flag,
         * no cursor, no queue -- an account is in this worklist for as long as it has live
         * messages in that conversation, and falls out of it the moment none remain.
         */
        $due = DB::select(<<<'SQL'
            SELECT m.id AS message_id
              FROM messages m
              JOIN conversations c
                ON c.id = m.conversation_id
               AND c.dm_lo_user_id = c.dm_hi_user_id
              JOIN users u ON u.id = c.dm_lo_user_id
             WHERE u.deleted_at IS NOT NULL
               AND m.deleted_at IS NULL
               AND m.type <> 'system'
               AND (CAST(:only AS bigint) IS NULL OR u.id = :only2)
             ORDER BY m.id ASC
             LIMIT :batch
        SQL, ['only' => $onlyUserId, 'only2' => $onlyUserId, 'batch' => self::BATCH]);

        $swept = 0;
        $skipped = 0;
        $failed = 0;

        foreach ($due as $row) {
            try {
                $this->delete->expire((int) $row->message_id) === null
                    ? $skipped++
                    : $swept++;
            } catch (Throwable $e) {
                // One row's failure is one row's failure -- `SweepExpired`'s own handling,
                // restated: logged loudly, loop continues, and the next run retries this row
                // for free because only the tombstone transaction removes it from the
                // worklist.
                $failed++;

                EventLog::critical('account.saved_messages_sweep_failed', [
                    'message_id' => (int) $row->message_id,
                    'error' => $e->getMessage(),
                ]);
            }
        }

        EventLog::write('account.saved_messages_erased', [
            'user_id' => $onlyUserId,
            'due' => count($due),
            'erased' => $swept,
        ]);

        return ['due' => count($due), 'swept' => $swept, 'skipped' => $skipped, 'failed' => $failed];
    }
}
