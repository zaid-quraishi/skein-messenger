<?php

declare(strict_types=1);

namespace App\Actions\Watermarks;

use App\Events\DeliveredUpdated;
use App\Support\GroupTicks;
use App\Support\Present;
use Illuminate\Support\Facades\DB;

/**
 * The symmetric statement to AdvanceRead: monotonic, clamped the same way, returning zero rows
 * on a no-op.
 */
final class AdvanceDelivered
{
    public function handle(int $conversationId, int $userId, int $seq): bool
    {
        /*
         * The `FROM participants old, others` join is here for the group tick and nothing else.
         * `AdvanceRead` already carried the self-join to report `delivery_advanced`; this
         * statement had no need of one until the aggregate gave it one, and it takes no extra
         * lock -- `old` is the very row being updated, read at its statement-start snapshot,
         * and `others` excludes `:me` so this advance cannot have moved it.
         */
        $row = DB::selectOne(GroupTicks::OTHERS_CTE.<<<'SQL'
            UPDATE participants p
               SET last_delivered_seq = LEAST(:seq, (SELECT last_seq FROM conversations WHERE id = :cid)),
                   last_delivered_at  = now(),
                   updated_at         = now()
              FROM participants old, others
             WHERE old.conversation_id = p.conversation_id
               AND old.user_id = p.user_id
               AND p.conversation_id = :cid2 AND p.user_id = :uid
               AND p.last_delivered_seq
                   < LEAST(:seq2, (SELECT last_seq FROM conversations WHERE id = :cid3))
            RETURNING p.last_delivered_seq, p.last_delivered_at,
                      (SELECT c.type FROM conversations c WHERE c.id = p.conversation_id) AS conv_type,
                      (SELECT bool_and(pp.accepted_at IS NOT NULL)
                         FROM participants pp
                        WHERE pp.conversation_id = p.conversation_id
                          AND pp.left_at IS NULL) AS accepted,
        SQL.GroupTicks::RETURNING, [
            'seq' => $seq, 'cid' => $conversationId,
            'cid2' => $conversationId, 'uid' => $userId,
            'seq2' => $seq, 'cid3' => $conversationId,
            'cid_o' => $conversationId, 'uid_o' => $userId,
        ]);

        if ($row === null) {
            return false;
        }

        if ($row->conv_type === 'group') {
            GroupTicks::broadcastIfMoved(
                $conversationId,
                readBefore: (int) $row->min_read_before,
                deliveredBefore: (int) $row->min_delivered_before,
                readAfter: (int) $row->min_read_after,
                deliveredAfter: (int) $row->min_delivered_after,
            );

            return true;
        }

        /*
         * `at` is the instant a device of `$userId` acknowledged holding the message -- so a
         * requester who can watch it move can poll the person they wrote to at will: send,
         * watch the stamp, learn they are awake.
         */
        $audience = $row->accepted ? Participants::of($conversationId) : [$userId];

        DeliveredUpdated::dispatch($conversationId, $audience, [
            'user_id' => $userId,
            'seq' => (int) $row->last_delivered_seq,
            'at' => Present::stamp($row->last_delivered_at),
        ]);

        return true;
    }
}
