<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Models\Conversation;
use Illuminate\Support\Facades\DB;

/**
 * Find-or-create for a direct conversation, expressed as one race-free statement rather than a
 * check-then-insert.
 *
 * There is no prior existence check, no advisory lock, and no after-the-fact repair.
 * `conversations_dm_pair_unique` is a partial unique index over the ordered pair, so `ON
 * CONFLICT ... Do NOTHING` makes two devices -- or two peers -- racing on the same DM converge
 * on exactly one row. Zero rows returned means the peer won, and the follow-up SELECT reads
 * their row.
 */
final class FindOrCreateDirectConversation
{
    public function handle(int $me, int $peer): Conversation
    {
        return DB::transaction(function () use ($me, $peer): Conversation {
            $inserted = DB::selectOne(<<<'SQL'
                INSERT INTO conversations
                    (type, created_by, dm_lo_user_id, dm_hi_user_id, last_message_at)
                VALUES
                    ('dm', :me,
                     LEAST(CAST(:a AS bigint), CAST(:b AS bigint)),
                     GREATEST(CAST(:c AS bigint), CAST(:d AS bigint)),
                     now())
                ON CONFLICT (dm_lo_user_id, dm_hi_user_id) WHERE dm_lo_user_id IS NOT NULL
                DO NOTHING
                RETURNING id
            SQL, ['me' => $me, 'a' => $me, 'b' => $peer, 'c' => $me, 'd' => $peer]);

            $id = $inserted->id ?? DB::selectOne(
                'SELECT id FROM conversations
                  WHERE dm_lo_user_id = LEAST(CAST(:a AS bigint), CAST(:b AS bigint))
                    AND dm_hi_user_id = GREATEST(CAST(:c AS bigint), CAST(:d AS bigint))',
                ['a' => $me, 'b' => $peer, 'c' => $me, 'd' => $peer],
            )?->id;

            $accepted = $inserted !== null && ! $this->shareAGroup($me, $peer)
                ? [$me]
                : [$me, $peer];

            // Idempotent and self-healing: a partially-created conversation from an
            // interrupted request converges on the next call rather than needing a repair job.
            foreach (array_unique([$me, $peer]) as $userId) {
                DB::statement(
                    'INSERT INTO participants (conversation_id, user_id, accepted_at)
                     VALUES (:cid, :uid,
                             CASE WHEN :uid2 = ANY(CAST(:accepted AS bigint[])) THEN now() END)
                     ON CONFLICT DO NOTHING',
                    [
                        'cid' => $id,
                        'uid' => $userId,
                        'uid2' => $userId,
                        'accepted' => '{'.implode(',', $accepted).'}',
                    ],
                );
            }

            return Conversation::query()->findOrFail($id);
        });
    }

    /**
     * The only tie that counts: a group where both are current members.
     *
     * A group co-member can already open a direct conversation with you in one tap, and
     * `ReadPresence` already serves them your presence for exactly that reason -- so holding
     * their first DM behind a request would be a gate against somebody who is already inside.
     */
    private function shareAGroup(int $me, int $peer): bool
    {
        return DB::selectOne(<<<'SQL'
            SELECT 1 AS tie
             WHERE EXISTS (
                 SELECT 1
                   FROM participants mine
                   JOIN participants theirs
                     ON theirs.conversation_id = mine.conversation_id
                    AND theirs.user_id = :peer AND theirs.left_at IS NULL
                   JOIN conversations g
                     ON g.id = mine.conversation_id AND g.type = 'group'
                  WHERE mine.user_id = :me AND mine.left_at IS NULL
             )
        SQL, ['peer' => $peer, 'me' => $me]) !== null;
    }
}
