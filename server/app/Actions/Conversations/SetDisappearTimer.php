<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Messaging\CreateSystemMessage;
use App\Actions\Watermarks\Participants;
use App\Events\ConversationChanged;
use App\Exceptions\ApiException;
use App\Support\Preview;
use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Set or clear a conversation's disappearing-message timer.
 *
 * NOT a `MembershipTransaction` operation, and the reason is one predicate: that machinery is
 * group-only by construction (`c.type = 'group'` in its allocate and its classifier), and the
 * timer is the first conversation-level setting that a DM carries too. So this action is
 * `PinMessage`'s authorisation — DM either side, group admins only, every refusal folded into
 * the same 404 a stranger gets — wrapped around `MembershipTransaction`'s allocation shape,
 * with the system message inserted through the same `CreateSystemMessage::insert()` both paths
 * already share.
 */
final class SetDisappearTimer
{
    private const PERMITTED = [86_400, 604_800, 7_776_000];

    public function __construct(private readonly CreateSystemMessage $messages) {}

    public function handle(int $conversationId, int $actorId, mixed $seconds): void
    {
        $seconds = $this->normalise($seconds);

        $target = DB::selectOne(<<<'SQL'
            SELECT c.type, p.role,
                   EXISTS (SELECT 1
                             FROM participants other
                             JOIN blocks b
                               ON (b.blocker_id = other.user_id AND b.blocked_id = :me2)
                               OR (b.blocker_id = :me3 AND b.blocked_id = other.user_id)
                            WHERE other.conversation_id = c.id
                              AND other.user_id <> :me4
                              AND other.left_at IS NULL
                              AND c.type = 'dm') AS blocked
              FROM conversations c
              JOIN participants p ON p.conversation_id = c.id
                                 AND p.user_id = :me
                                 AND p.left_at IS NULL
             WHERE c.id = :cid
        SQL, ['me' => $actorId, 'me2' => $actorId, 'me3' => $actorId, 'me4' => $actorId, 'cid' => $conversationId]);

        if ($target === null) {
            throw ApiException::notFound();
        }

        if ($target->type === 'group' && $target->role !== 'admin') {
            throw ApiException::notFound();
        }

        /*
         * The block gate, `SendMessage`'s own conjunct verbatim and for its reason: this is
         * the first DM-capable conversation mutation that bumps the chat list, moves
         * `last_seq` and mints a transcript row — without this, a blocked user could ring the
         * blocker's chat list forever by toggling the timer. Either direction refuses, folded
         * into the same 404, exactly as a send is. The allocation below repeats the conjunct
         * under lock; this is the advisory fast path.
         */
        if ((bool) $target->blocked) {
            throw ApiException::notFound();
        }

        DB::transaction(function () use ($conversationId, $actorId, $seconds) {
            /*
             * The allocation, `MembershipTransaction::allocate()`'s shape minus its group
             * predicate: seq and rev for the system message, the chat-list denormalisation for
             * its preview, the column itself, and `updated_at` — which is what puts the new
             * value on the conversation delta with no cursor of its own.
             */
            $allocation = DB::selectOne(<<<'SQL'
                UPDATE conversations c
                   SET last_seq               = c.last_seq + 1,
                       last_rev               = c.last_rev + 1,
                       last_message_at        = now(),
                       last_message_preview   = :preview,
                       last_message_sender_id = NULL,
                       updated_at             = now(),
                       disappear_seconds      = CAST(:value AS integer)
                 WHERE c.id = :cid
                   AND c.disappear_seconds IS DISTINCT FROM CAST(:value2 AS integer)
                   AND NOT EXISTS (SELECT 1
                                     FROM participants other
                                     JOIN blocks b
                                       ON (b.blocker_id = other.user_id AND b.blocked_id = :me)
                                       OR (b.blocker_id = :me2 AND b.blocked_id = other.user_id)
                                    WHERE other.conversation_id = c.id
                                      AND other.user_id <> :me3
                                      AND other.left_at IS NULL
                                      AND c.type = 'dm')
                RETURNING c.last_seq AS seq, c.last_rev AS rev
            SQL, [
                'preview' => Preview::systemMarker(SystemEvent::TIMER_CHANGED),
                'value' => $seconds,
                'value2' => $seconds,
                'me' => $actorId,
                'me2' => $actorId,
                'me3' => $actorId,
                'cid' => $conversationId,
            ]);

            // Matched nothing means the value already held (the successful no-op) or a block
            // landed between step 0 and this lock (in which case refusing loudly would tell
            // the blocked party something the fold exists to withhold). Either way the
            // transaction has nothing to commit and nothing to say.
            if ($allocation === null) {
                return;
            }

            $this->messages->insert(
                $conversationId,
                (int) $allocation->seq,
                (int) $allocation->rev,
                SystemEvent::timerChanged($actorId, $seconds),
            );

            ConversationChanged::dispatch($conversationId, Participants::of($conversationId));
        });
    }

    /** Null clears; otherwise the value must be one of the three the product offers. */
    private function normalise(mixed $seconds): ?int
    {
        if ($seconds === null) {
            return null;
        }

        if ((is_int($seconds) || (is_string($seconds) && ctype_digit($seconds)))
            && in_array((int) $seconds, self::PERMITTED, true)) {
            return (int) $seconds;
        }

        throw ApiException::validation(['seconds' => ['invalid']]);
    }
}
