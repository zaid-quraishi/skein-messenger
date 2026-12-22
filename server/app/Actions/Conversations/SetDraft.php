<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use Illuminate\Support\Facades\DB;

/**
 * The unsent half of a conversation, on the acting user's own participant row.
 *
 * Like `SetPinned` and `SetMuted` this writes one row the user owns, so it is invisible to
 * every other participant by construction rather than by a filter somebody has to remember, and
 * it bumps `updated_at` so the value reaches their other devices through the metadata delta --
 * no new feed, no new cursor.
 */
final class SetDraft
{
    /** @return bool whether the row was written -- the caller's `stored` bit. */
    public function handle(int $conversationId, int $userId, ?string $draft, string $updatedAt): bool
    {
        return DB::update(<<<'SQL'
            UPDATE participants
               SET draft            = :draft,
                   draft_updated_at = CAST(:stamp AS timestamptz),
                   updated_at       = now()
             WHERE conversation_id = :cid AND user_id = :uid
               AND (draft_updated_at IS NULL OR draft_updated_at < CAST(:stamp2 AS timestamptz))
               AND (
                       CAST(:stamp3 AS timestamptz) <= now()
                    OR draft_cleared_at IS NULL
                    OR draft_cleared_at <= now() - interval '5 seconds'
                   )
        SQL, [
            'draft' => $draft,
            'stamp' => $updatedAt,
            'cid' => $conversationId,
            'uid' => $userId,
            'stamp2' => $updatedAt,
            'stamp3' => $updatedAt,
        ]) > 0;
    }
}
