<?php

declare(strict_types=1);

namespace App\Actions\Watermarks;

use Illuminate\Support\Facades\DB;

/**
 * The current participant user ids of a conversation, for addressing the per-user broadcast
 * channels.
 *
 * Both queries here join `users` and exclude `deleted_at IS NOT NULL`.
 */
final class Participants
{
    /** @return list<int> */
    public static function of(int $conversationId): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT p.user_id
              FROM participants p
              JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
             WHERE p.conversation_id = :cid AND p.left_at IS NULL
        SQL, ['cid' => $conversationId]);

        return array_map(fn (object $r) => (int) $r->user_id, $rows);
    }

    /**
     * The same list, but empty while the conversation is still a message request.
     *
     * All-or-nothing rather than "the accepted participants", and the difference is the whole
     * point.
     *
     * @return list<int>
     */
    public static function ofAcceptedConversation(int $conversationId): array
    {
        $rows = DB::select(<<<'SQL'
            SELECT p.user_id
              FROM participants p
              JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
             WHERE p.conversation_id = :cid AND p.left_at IS NULL
               AND NOT EXISTS (
                   SELECT 1
                     FROM participants q
                    WHERE q.conversation_id = p.conversation_id
                      AND q.left_at IS NULL
                      AND q.accepted_at IS NULL
               )
        SQL, ['cid' => $conversationId]);

        return array_map(fn (object $r) => (int) $r->user_id, $rows);
    }
}
