<?php

declare(strict_types=1);

namespace App\Actions\Watermarks;

use App\Events\ConversationChanged;
use App\Events\DeliveredUpdated;
use App\Events\ReadUpdated;
use App\Support\GroupTicks;
use App\Support\Present;
use Illuminate\Support\Facades\DB;

/** One conditional statement, clamped to the conversation's frontier. */
final class AdvanceRead
{
    public function handle(int $conversationId, int $userId, int $seq): bool
    {
        /*
         * The `FROM participants old` self-join reads the row as it stood at statement start,
         * so `RETURNING` can report whether delivery advanced without a second query and
         * without inferring it from timestamps -- which would be wrong the moment two writes
         * shared one transaction clock. It takes no extra lock: the row is already the one
         * being updated.
         */
        $row = DB::selectOne(GroupTicks::OTHERS_CTE.<<<'SQL'
            UPDATE participants p
               SET last_read_seq      = LEAST(:seq, (SELECT last_seq FROM conversations WHERE id = :cid)),
                   last_read_at       = now(),
                   last_delivered_seq = GREATEST(
                       p.last_delivered_seq,
                       LEAST(:seq2, (SELECT last_seq FROM conversations WHERE id = :cid2))
                   ),
                   last_delivered_at  = CASE
                       WHEN p.last_delivered_seq
                            < LEAST(:seq3, (SELECT last_seq FROM conversations WHERE id = :cid3))
                       THEN now() ELSE p.last_delivered_at END,
                   marked_unread      = false,
                   updated_at         = now()
              FROM participants old, others
             WHERE old.conversation_id = p.conversation_id
               AND old.user_id = p.user_id
               AND p.conversation_id = :cid4 AND p.user_id = :uid
               AND p.last_read_seq
                   < LEAST(:seq4, (SELECT last_seq FROM conversations WHERE id = :cid5))
            RETURNING p.last_read_seq, p.last_read_at,
                      p.last_delivered_seq, p.last_delivered_at,
                      (p.last_delivered_seq > old.last_delivered_seq) AS delivery_advanced,
                      old.marked_unread AS was_marked,
                      (SELECT c.type FROM conversations c WHERE c.id = p.conversation_id) AS conv_type,
                      (SELECT bool_and(u.read_receipts
                                       AND pp.accepted_at IS NOT NULL)
                         FROM participants pp
                         JOIN users u ON u.id = pp.user_id
                        WHERE pp.conversation_id = p.conversation_id
                          AND pp.left_at IS NULL) AS receipts_disclosed,
                      -- And acceptance ALONE, which the line above cannot serve: it folds
                      -- `read_receipts` in, and the delivered frame below is disclosed
                      -- whatever the receipts toggle says. `AdvanceDelivered` carries the
                      -- identical column for the identical reason.
                      (SELECT bool_and(pp.accepted_at IS NOT NULL)
                         FROM participants pp
                        WHERE pp.conversation_id = p.conversation_id
                          AND pp.left_at IS NULL) AS accepted,
        SQL.GroupTicks::RETURNING, [
            'seq' => $seq, 'cid' => $conversationId,
            'seq2' => $seq, 'cid2' => $conversationId,
            'seq3' => $seq, 'cid3' => $conversationId,
            'cid4' => $conversationId, 'uid' => $userId,
            'seq4' => $seq, 'cid5' => $conversationId,
            'cid_o' => $conversationId, 'uid_o' => $userId,
        ]);

        if ($row === null) {
            $this->clearMark($conversationId, $userId);

            return false;
        }

        if ($row->was_marked) {
            ConversationChanged::dispatch($conversationId, [$userId]);
        }

        ReadWake::toOwnDevices($userId, $conversationId);

        $self = [
            'user_id' => $userId,
            'seq' => (int) $row->last_read_seq,
            'at' => Present::stamp($row->last_read_at),
        ];

        /*
         * The type branch. For a group no per-user frame reaches a peer -- not fewer of them,
         * none -- and one `ticks.update` takes their place only when the aggregate moved.
         */
        if ($row->conv_type === 'group') {
            ReadUpdated::dispatch($conversationId, [$userId], $self);

            GroupTicks::broadcastIfMoved(
                $conversationId,
                readBefore: (int) $row->min_read_before,
                deliveredBefore: (int) $row->min_delivered_before,
                readAfter: (int) $row->min_read_after,
                deliveredAfter: (int) $row->min_delivered_after,
            );

            return true;
        }

        $participants = Participants::of($conversationId);

        $readAudience = $row->receipts_disclosed ? $participants : [$userId];
        $deliveredAudience = $row->accepted ? $participants : [$userId];

        ReadUpdated::dispatch($conversationId, $readAudience, $self);

        if ($row->delivery_advanced) {
            DeliveredUpdated::dispatch($conversationId, $deliveredAudience, [
                'user_id' => $userId,
                'seq' => (int) $row->last_delivered_seq,
                'at' => Present::stamp($row->last_delivered_at),
            ]);
        }

        return true;
    }

    private function clearMark(int $conversationId, int $userId): void
    {
        $cleared = DB::selectOne(<<<'SQL'
            UPDATE participants
               SET marked_unread = false,
                   updated_at    = now()
             WHERE conversation_id = :cid AND user_id = :uid
               AND left_at IS NULL
               AND marked_unread
            RETURNING 1 AS cleared
        SQL, ['cid' => $conversationId, 'uid' => $userId]);

        if ($cleared !== null) {
            ConversationChanged::dispatch($conversationId, [$userId]);
        }
    }
}
