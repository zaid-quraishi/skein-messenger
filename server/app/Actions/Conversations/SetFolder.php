<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Events\ConversationChanged;
use App\Exceptions\ApiException;
use Illuminate\Support\Facades\DB;

/**
 * Filing lives on the acting user's own participant row, so it is invisible to every other
 * participant by construction rather than by a filter someone has to remember.
 *
 * `SetPinned`'s class, with one extra conjunct. The write is unconditional in the same sense:
 * filing a conversation into the folder it already sits in succeeds and leaves the same value,
 * and `updated_at` is bumped either way so the change reaches the user's other devices through
 * `participants_delta_idx` and the metadata delta -- a re-delivered row that says the same
 * thing is applied idempotently and costs nothing.
 */
final class SetFolder
{
    public function handle(int $conversationId, int $userId, ?int $folderId): void
    {
        $updated = DB::update(<<<'SQL'
            UPDATE participants p
               SET folder_id  = :folder,
                   updated_at = now()
             WHERE p.conversation_id = :cid AND p.user_id = :uid
               AND (CAST(:folder2 AS bigint) IS NULL
                    OR EXISTS (SELECT 1 FROM folders f
                                WHERE f.id = CAST(:folder3 AS bigint) AND f.user_id = :uid2))
        SQL, [
            'folder' => $folderId,
            'cid' => $conversationId,
            'uid' => $userId,
            'folder2' => $folderId,
            'folder3' => $folderId,
            'uid2' => $userId,
        ]);

        if ($updated === 0) {
            throw ApiException::notFound();
        }

        ConversationChanged::dispatch($conversationId, [$userId]);
    }
}
