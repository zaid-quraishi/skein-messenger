<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\ReactionChanged;
use App\Exceptions\ApiException;
use App\Support\EmojiNormaliser;
use App\Support\MessageSerialiser;
use Illuminate\Support\Facades\DB;

/**
 * The react transaction: four statements plus one unlocked classify.
 *
 * `EditMessage`'s shape with the sibling write on the end, and `DeleteMessage`'s repeat-delete
 * short-circuit in front of it.
 */
final class ReactMessage
{
    /**
     * @return array{cid: int, d: array<string, mixed>}
     *
     * @throws ApiException 422 for a malformed emoji, then 404 / 410 / 422 as
     *                      the message's own state dictates
     */
    public function set(int $messageId, int $userId, mixed $rawEmoji): array
    {
        return $this->apply($messageId, $userId, EmojiNormaliser::normalise($rawEmoji));
    }

    /**
     * @return array{cid: int, d: array<string, mixed>}
     *
     * @throws ApiException 404 / 410 / 422
     */
    public function clear(int $messageId, int $userId): array
    {
        return $this->apply($messageId, $userId, null);
    }

    /** @return array{cid: int, d: array<string, mixed>} */
    private function apply(int $messageId, int $userId, ?string $emoji): array
    {
        /*
         * Step 0 -- the classify. It authorises, refuses nothing specific, and probes the
         * no-op, in one unlocked SELECT.
         *
         * Zero rows is one 404 covering "no such message", "a message in a conversation you are
         * not in" and "a conversation you have left" -- identical in classification and in
         * every field, the non-disclosure rule `EditMessage` and `DeleteMessage` already apply.
         *
         * The `JOIN participants` is load-bearing and must not be dropped as redundant with the
         * transaction's own EXISTS.
         */
        $target = DB::selectOne(<<<'SQL'
            SELECT m.id, m.conversation_id, m.rev, m.sender_id, m.type, m.deleted_at,
                   r.emoji AS mine
              FROM messages m
              JOIN participants p ON p.conversation_id = m.conversation_id
                                 AND p.user_id = :me
                                 AND p.left_at IS NULL
              LEFT JOIN reactions r ON r.message_id = m.id AND r.user_id = :me2
             WHERE m.id = :id
        SQL, ['me' => $userId, 'me2' => $userId, 'id' => $messageId]);

        if ($target === null) {
            throw ApiException::notFound();
        }

        /*
         * Step 0.5 -- the no-op short-circuit. No transaction, no `rev`, no dispatch, no push.
         * Both null is "clear a clear"; both equal is "set a set".
         */
        if ($emoji === $target->mine && $target->deleted_at === null && $target->type !== 'system') {
            return $this->ack($target);
        }

        $result = DB::transaction(function () use ($target, $userId, $emoji) {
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

            /*
             * Step 2 -- the guarded write, and the mutable-condition gate under lock. Zero rows
             * calls `refuse()`, which rolls step 1 back and therefore RETURNS the allocation: a
             * refused react consumes no `rev` and leaves `last_rev` exactly where it was.
             *
             * `deleted_at` and `type` were read by the classify and not acted on there
             * precisely so they could be tested here, where a delete committing between the two
             * cannot slip past.
             */
            $bumped = DB::selectOne(<<<'SQL'
                UPDATE messages
                   SET rev = :rev
                 WHERE id = :mid
                   AND deleted_at IS NULL
                   AND type <> 'system'
                RETURNING id, conversation_id, rev
            SQL, ['rev' => $allocation->rev, 'mid' => $target->id]);

            if ($bumped === null) {
                $this->refuse((int) $target->id);
            }

            /*
             * Step 3 -- the sibling write, last, per the lock order.
             *
             * `ON CONFLICT (message_id, user_id) DO UPDATE SET emoji` IS the set operation: one
             * statement, no read-then-write, no race. The one-per-user rule is held by the
             * primary key rather than by this action's good behaviour.
             */
            if ($emoji === null) {
                DB::delete(
                    'DELETE FROM reactions WHERE message_id = :mid AND user_id = :me',
                    ['mid' => $target->id, 'me' => $userId],
                );
            } else {
                DB::insert(<<<'SQL'
                    INSERT INTO reactions (message_id, user_id, emoji, created_at)
                    VALUES (:mid, :me, :emoji, now())
                    ON CONFLICT (message_id, user_id)
                    DO UPDATE SET emoji = excluded.emoji, created_at = excluded.created_at
                SQL, ['mid' => $target->id, 'me' => $userId, 'emoji' => $emoji]);
            }

            // afterCommit, so a rolled-back react dispatches nothing with no explicit ordering
            // code anywhere. Its listener is `Jobs\FanOutReaction`, which broadcasts the frame
            // and decides the push; if it never runs, every device still converges through the
            // ordinary delta, because the `rev` allocated above is what the delta pages by.
            ReactionChanged::dispatch(
                (int) $target->id,
                (int) $target->conversation_id,
                $userId,
                $emoji !== null,
            );

            return $bumped;
        }, attempts: 1);

        return $this->ack($result);
    }

    /**
     * The zero-row classifier: one unlocked probe, on the FAILURE path only, mirroring
     * `SendMessage::refuseBinding()` including its final arm. A successful react pays nothing
     * for this.
     *
     * Both specific refusals are safe to be specific because step 0's `JOIN participants`
     * already established that the caller is a current participant of the message's
     * conversation -- they have been shown this message, so naming its type or its tombstone
     * discloses nothing they did not already hold.
     */
    private function refuse(int $messageId): never
    {
        $row = DB::selectOne(
            'SELECT type, deleted_at FROM messages WHERE id = :id',
            ['id' => $messageId],
        );

        if ($row === null) {
            throw ApiException::notFound();
        }

        if ($row->deleted_at !== null) {
            throw ApiException::messageGone();
        }

        if ($row->type === 'system') {
            throw ApiException::validation(['message_id' => ['not_reactable']]);
        }

        /*
         * Unreachable by any state this probe can observe: the guarded write matched nothing
         * while every condition it tests now holds. A message cannot become un-deleted or stop
         * being a `system` row, so the only thing left is a row that changed underneath in a
         * way the schema forbids -- reported as the same indistinguishable 404 rather than
         * guessed at.
         */
        throw ApiException::notFound();
    }

    /**
     * `d` carries three keys -- `message_id`, `rev`, `reactions` -- and the reactions list is
     * produced by `MessageSerialiser::reactionsFor()` rather than assembled here, because there
     * are two producers of that shape (the wire row and this body) and one function is what
     * makes "one shape" structural.
     *
     * @param  object  $row  anything carrying `id`, `conversation_id` and `rev`
     *                       -- the classify row on the no-op path, the guarded
     *                       write's RETURNING row on the committed one
     * @return array{cid: int, d: array<string, mixed>}
     */
    private function ack(object $row): array
    {
        return [
            'cid' => (int) $row->conversation_id,
            'd' => [
                'message_id' => (int) $row->id,
                'rev' => (int) $row->rev,
                'reactions' => MessageSerialiser::reactionsFor((int) $row->id),
            ],
        ];
    }
}
