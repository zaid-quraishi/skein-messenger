<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\PollChanged;
use App\Exceptions\ApiException;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/**
 * Closing a poll.
 *
 * `closed_at` is set exactly once. That is expressed as `WHERE closed_at IS NULL` on the update
 * rather than as a read-then-decide, so two devices racing the same close produce one write and
 * one no-op with no lock of their own and no window between the two statements.
 *
 * A repeat close is therefore idempotent and answered 200, not refused. The author asked for
 * the poll to be closed; it is closed; there is nothing to report.
 */
final class ClosePoll
{
    /** @return array{message_id: int, rev: int, poll: array<string, mixed>} */
    public function handle(int $messageId, int $userId): array
    {
        /*
         * Step 0 -- classify, with the participation JOIN first for `ReactMessage`'s reason:
         * every more specific refusal below is safe only because it is speaking to someone who
         * can already see the poll.
         *
         * Authorship IS tested here and not only under lock, unlike the mutable conditions:
         * `sender_id` never changes, so there is no window for it to change in and no reason
         * to carry the refusal into the transaction.
         */
        $target = DB::selectOne(<<<'SQL'
            SELECT m.id, m.conversation_id, m.rev, m.sender_id, m.type, m.deleted_at,
                   p.closed_at
              FROM messages m
              JOIN participants part ON part.conversation_id = m.conversation_id
                                    AND part.user_id = :me
                                    AND part.left_at IS NULL
              LEFT JOIN polls p ON p.message_id = m.id
             WHERE m.id = :id
        SQL, ['me' => $userId, 'id' => $messageId]);

        if ($target === null || $target->type !== 'poll') {
            throw ApiException::notFound();
        }

        if ((int) $target->sender_id !== $userId) {
            // Folded into the same 404 a stranger's poll gets: "not yours to close" and "no
            // such poll" answer identically, so the refusal never confirms that someone else's
            // poll exists.
            throw ApiException::notFound();
        }

        /*
         * Step 0.5 -- the no-op short-circuit. An already-closed poll allocates no `rev`,
         * dispatches nothing and wakes nobody, for the reason every short-circuit in this
         * codebase exists: an at-least-once outbox makes replay the expected case, and
         * re-closing would redeliver the whole poll to every participant to record a change
         * that did not happen.
         */
        if ($target->closed_at !== null) {
            return $this->ack((int) $target->id, (int) $target->rev);
        }

        return DB::transaction(function () use ($target, $userId) {
            $allocation = DB::selectOne(<<<'SQL'
                UPDATE conversations c
                   SET last_rev   = c.last_rev + 1,
                       updated_at = now()
                 WHERE c.id = :cid
                   AND EXISTS (SELECT 1 FROM participants p
                                WHERE p.conversation_id = c.id
                                  AND p.user_id = :me
                                  AND p.left_at IS NULL)
                RETURNING c.last_rev AS rev
            SQL, ['cid' => $target->conversation_id, 'me' => $userId]);

            if ($allocation === null) {
                throw ApiException::notFound();
            }

            // The one-way door. Zero rows means someone closed it between the classify and
            // here, which rolls the allocation back -- a raced close consumes no `rev`.
            $closed = DB::update(
                'UPDATE polls SET closed_at = now() WHERE message_id = :mid AND closed_at IS NULL',
                ['mid' => $target->id],
            );

            if ($closed === 0) {
                throw ApiException::notFound();
            }

            $bumped = DB::selectOne(<<<'SQL'
                UPDATE messages
                   SET rev = :rev
                 WHERE id = :mid
                   AND deleted_at IS NULL
                   AND type = 'poll'
                RETURNING id, rev
            SQL, ['rev' => $allocation->rev, 'mid' => $target->id]);

            if ($bumped === null) {
                throw ApiException::messageGone();
            }

            PollChanged::dispatch((int) $target->id, (int) $target->conversation_id);

            return $this->ack((int) $bumped->id, (int) $bumped->rev);
        }, attempts: 1);
    }

    /** @return array{message_id: int, rev: int, poll: array<string, mixed>} */
    private function ack(int $messageId, int $rev): array
    {
        return [
            'message_id' => $messageId,
            'rev' => $rev,
            'poll' => MessageSerialiser::pollFor($messageId) ?? [],
        ];
    }
}
