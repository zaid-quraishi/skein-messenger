<?php

declare(strict_types=1);

namespace App\Actions\Watermarks;

use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;

/**
 * Mark as unread is a FLAG beside the read watermark, and moves no watermark.
 *
 * It sets `participants.marked_unread` on the acting user's own row. Any read request from any
 * of their devices clears it (`AdvanceRead`, a no-op seq included, which is "open a chat that
 * is already read"), and so does their own send (`SendMessage` step 3).
 */
final class MarkUnread
{
    public function handle(int $conversationId, int $userId): bool
    {
        $row = DB::selectOne(<<<'SQL'
            UPDATE participants
               SET marked_unread = true,
                   updated_at    = now()
             WHERE conversation_id = :cid AND user_id = :uid
               AND left_at IS NULL
               AND NOT marked_unread
            RETURNING 1 AS changed
        SQL, ['cid' => $conversationId, 'uid' => $userId]);

        if ($row === null) {
            return false;
        }

        ConversationChanged::dispatch($conversationId, [$userId]);

        return true;
    }
}
