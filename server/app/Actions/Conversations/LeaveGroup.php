<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Support\SystemEvent;
use Illuminate\Support\Facades\DB;

/**
 * Leave a group, and promote a successor if that departure would otherwise leave a populated
 * group with no admin.
 *
 * Leaving acts only on the requester -- there is no route by which one user makes another
 * leave, and `member_left` names its actor rather than a target for exactly that reason. No
 * approval is required and no participant can prevent it, irrespective of role.
 */
final class LeaveGroup
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId): void
    {
        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId) {
            $tx->event(
                $conversationId,
                SystemEvent::MEMBER_LEFT,
                $actorId,
                write: fn () => DB::update(<<<'SQL'
                    UPDATE participants
                       SET left_at = now(), updated_at = now()
                     WHERE conversation_id = :cid AND user_id = :me AND left_at IS NULL
                SQL, ['cid' => $conversationId, 'me' => $actorId]),
                event: fn () => SystemEvent::memberLeft($actorId),
            );

            $successor = $this->successor($conversationId, $actorId);

            if ($successor === null) {
                return;
            }

            /*
             * A second event in the same transaction: allocate, write, insert again. Legal
             * because the standing lock order constrains the first acquisition per table, and
             * this transaction already holds the `conversations` row. Two `seq` values in a
             * deterministic order -- departure then promotion -- is what makes two clients
             * render the same story.
             */
            $tx->event(
                $conversationId,
                SystemEvent::MEMBER_PROMOTED,
                null,
                write: fn () => DB::update(<<<'SQL'
                    UPDATE participants
                       SET role = 'admin', updated_at = now()
                     WHERE conversation_id = :cid AND user_id = :successor AND left_at IS NULL
                SQL, ['cid' => $conversationId, 'successor' => $successor]),
                event: fn () => SystemEvent::memberPromoted(null, $successor),
            );
        });
    }

    /**
     * The longest-standing remaining participant, or null when an admin remains or nobody
     * does.
     *
     * Unlocked, and race-free for the structural reason: it runs after step 1's lock, which
     * every membership operation on this conversation must take first, and after this
     * transaction's own leave write -- so it sees the leaver as departed.
     *
     * The "is there still an admin" test is a `NOT EXISTS` inside the same statement rather
     * than a separate query, so the two facts cannot be read at two different instants.
     */
    private function successor(int $conversationId, int $actorId): ?int
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT p.user_id
              FROM participants p
             WHERE p.conversation_id = :cid
               AND p.left_at IS NULL
               AND p.user_id <> :me
               AND NOT EXISTS (SELECT 1 FROM participants a
                                WHERE a.conversation_id = :cid2
                                  AND a.left_at IS NULL
                                  AND a.role = 'admin')
             ORDER BY p.joined_at ASC, p.user_id ASC
             LIMIT 1
        SQL, ['cid' => $conversationId, 'me' => $actorId, 'cid2' => $conversationId]);

        return $row === null ? null : (int) $row->user_id;
    }
}
