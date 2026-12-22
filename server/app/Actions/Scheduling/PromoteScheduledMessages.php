<?php

declare(strict_types=1);

namespace App\Actions\Scheduling;

use App\Actions\Messaging\SendMessage;
use App\Data\SendMessageData;
use App\Exceptions\ApiException;
use App\Support\ErrorCode;
use App\Support\EventLog;
use Illuminate\Support\Facades\DB;
use Throwable;

final class PromoteScheduledMessages
{
    /**
     * Served by `scheduled_messages_due_idx (scheduled_at) WHERE canceled_at IS NULL AND
     * promoted_at IS NULL`, whose predicate is exactly the two absences below.
     *
     * Ordered by `(scheduled_at, id)` so a drain is oldest-first and deterministic, which
     * matters when two messages to one conversation come due in the same tick: they promote in
     * the order they were scheduled and therefore take `seq` values in that order.
     */
    private const DUE = <<<'SQL'
        SELECT id, conversation_id, sender_id, sender_device_id, client_id,
               type, body, parent_message_id
          FROM scheduled_messages
         WHERE scheduled_at <= now()
           AND canceled_at IS NULL
           AND promoted_at IS NULL
         ORDER BY scheduled_at, id
         LIMIT %d
    SQL;

    /**
     * The guarded claim. Both absences are re-tested HERE rather than trusted from the due
     * query: a cancel committing between the two is precisely the race this exists to lose
     * cleanly, and zero rows is the honest report of it.
     */
    private const CLAIM = <<<'SQL'
        UPDATE scheduled_messages
           SET promoted_at = now()
         WHERE id = :id AND canceled_at IS NULL AND promoted_at IS NULL
    SQL;

    public function __construct(private readonly SendMessage $send) {}

    public function handle(): array
    {
        // `LIMIT` is interpolated, not bound: PDO sends every parameter as text and Postgres
        // refuses `LIMIT $1` typed that way. The value is an int cast out of config, so there
        // is nothing here to inject -- `EvictMedia` makes the same call for the same reason.
        $rows = DB::select(sprintf(self::DUE, (int) config('skein.scheduling.promote_batch')));

        $counts = ['due' => count($rows), 'promoted' => 0, 'refused' => 0, 'deferred' => 0, 'skipped' => 0];

        foreach ($rows as $row) {
            $counts[$this->promote($row)]++;
        }

        EventLog::write('sched.promoted', $counts);

        return $counts;
    }

    /**
     * One row, one transaction, and the four outcomes a run can have for it.
     *
     * @return 'promoted'|'refused'|'deferred'|'skipped'
     */
    private function promote(object $row): string
    {
        try {
            $claimed = DB::transaction(function () use ($row): bool {
                if (DB::update(self::CLAIM, ['id' => $row->id]) === 0) {
                    // Cancelled between the due read and here, or a second runner won. Nothing
                    // is sent and nothing is written.
                    return false;
                }

                $this->send->handle(SendMessageData::fromScheduled($row));

                return true;
            }, attempts: 1);
        } catch (Throwable $e) {
            return $this->classify($row, $e);
        }

        return $claimed ? 'promoted' : 'skipped';
    }

    /**
     * The send threw, so the transaction rolled back and the claim went with it. What happens
     * next is decided by `ErrorCode::retryable()` and nothing else.
     */
    private function classify(object $row, Throwable $e): string
    {
        $code = $e instanceof ApiException ? $e->errorCode : ErrorCode::ServerError;

        if ($code->retryable()) {
            // No new state. The row stays due and the next tick retries it.
            EventLog::warn('sched.deferred', [
                'scheduled_id' => (int) $row->id,
                'conversation_id' => (int) $row->conversation_id,
                'sender_id' => (int) $row->sender_id,
                'code' => $code->value,
            ]);

            return 'deferred';
        }

        /*
         * Permanent. The stamp is written by its own guarded statement rather than inside the
         * rolled-back transaction, and it is guarded for the claim's reason: a cancel that
         * landed in the meantime must still win, so a cancelled row is left cancelled rather
         * than being marked promoted.
         */
        DB::update(self::CLAIM, ['id' => $row->id]);

        EventLog::write('sched.refused', [
            'scheduled_id' => (int) $row->id,
            'conversation_id' => (int) $row->conversation_id,
            'sender_id' => (int) $row->sender_id,
            'client_id' => (string) $row->client_id,
            'code' => $code->value,
        ]);

        return 'refused';
    }
}
