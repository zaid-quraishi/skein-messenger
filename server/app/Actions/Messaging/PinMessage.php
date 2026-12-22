<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Events\PinChanged;
use App\Exceptions\ApiException;
use Illuminate\Support\Facades\DB;

/**
 * Pin and unpin.
 *
 * Everything structural is the react path: classify by participation, a no-op short-circuit
 * that allocates nothing for a resubmitted end state, the narrow `rev` allocation that cannot
 * touch the chat list, the guarded bump, the sibling write last.
 */
final class PinMessage
{
    /** @return array{message_id: int, rev: int, pinned: bool} */
    public function set(int $messageId, int $userId): array
    {
        return $this->apply($messageId, $userId, pinned: true);
    }

    /** @return array{message_id: int, rev: int, pinned: bool} */
    public function clear(int $messageId, int $userId): array
    {
        return $this->apply($messageId, $userId, pinned: false);
    }

    /** @return array{message_id: int, rev: int, pinned: bool} */
    private function apply(int $messageId, int $userId, bool $pinned): array
    {
        $target = DB::selectOne(<<<'SQL'
            SELECT m.id, m.conversation_id, m.rev, m.type, m.deleted_at,
                   c.type AS conversation_type, part.role,
                   (pin.message_id IS NOT NULL) AS is_pinned
              FROM messages m
              JOIN conversations c ON c.id = m.conversation_id
              JOIN participants part ON part.conversation_id = m.conversation_id
                                    AND part.user_id = :me
                                    AND part.left_at IS NULL
              LEFT JOIN message_pins pin ON pin.message_id = m.id
             WHERE m.id = :id
        SQL, ['me' => $userId, 'id' => $messageId]);

        if ($target === null) {
            throw ApiException::notFound();
        }

        /*
         * The gate. Groups: admins only. DMs: either side. Folded into the same 404 every
         * other refusal here takes -- "you may not pin in this group" tells a member nothing
         * the roster does not already show, but a distinct code would still be a distinct code
         * to keep in step for zero client action, since the affordance is simply not drawn for
         * non-admins.
         */
        if ($target->conversation_type === 'group' && $target->role !== 'admin') {
            throw ApiException::notFound();
        }

        // A system row is about the conversation, not of it; a tombstone has nothing left to
        // point at. Both refuse before any allocation.
        if ($target->type === 'system' || $target->deleted_at !== null) {
            throw ApiException::notFound();
        }

        /*
         * Step 0.5 -- the no-op short-circuit, `ReactMessage`'s and for its reason: an
         * at-least-once outbox makes replay the expected case, and a `rev` allocated for a
         * change that did not happen redelivers the whole row to every device.
         */
        if ((bool) $target->is_pinned === $pinned) {
            return [
                'message_id' => (int) $target->id,
                'rev' => (int) $target->rev,
                'pinned' => $pinned,
            ];
        }

        return DB::transaction(function () use ($target, $userId, $pinned) {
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

            $bumped = DB::selectOne(<<<'SQL'
                UPDATE messages
                   SET rev = :rev
                 WHERE id = :mid
                   AND deleted_at IS NULL
                   AND type <> 'system'
                RETURNING id, rev
            SQL, ['rev' => $allocation->rev, 'mid' => $target->id]);

            if ($bumped === null) {
                throw ApiException::messageGone();
            }

            // The sibling write, LAST, per the lock order. ON CONFLICT DO NOTHING keeps a
            // raced double-set at one row with one attribution -- first pinner wins the
            // credit, which is also the honest answer.
            if ($pinned) {
                DB::insert(<<<'SQL'
                    INSERT INTO message_pins (message_id, conversation_id, pinned_by)
                    VALUES (:mid, :cid, :me)
                    ON CONFLICT (message_id) DO NOTHING
                SQL, ['mid' => $target->id, 'cid' => $target->conversation_id, 'me' => $userId]);
            } else {
                DB::delete('DELETE FROM message_pins WHERE message_id = :mid', ['mid' => $target->id]);
            }

            PinChanged::dispatch((int) $target->id, (int) $target->conversation_id);

            return [
                'message_id' => (int) $bumped->id,
                'rev' => (int) $bumped->rev,
                'pinned' => $pinned,
            ];
        }, attempts: 1);
    }
}
