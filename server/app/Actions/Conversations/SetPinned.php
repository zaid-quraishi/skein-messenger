<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;

/**
 * Pinning lives on the acting user's own participant row, so it is invisible to every other
 * participant by construction rather than by a filter someone has to remember.
 *
 * The write is unconditional, which is what makes it idempotent in both directions: pinning an
 * already-pinned conversation succeeds and leaves the same value. `updated_at` is bumped either
 * way so the change reaches the user's other devices through the metadata delta -- a
 * re-delivered row that says the same thing is applied idempotently and costs nothing.
 */
final class SetPinned
{
    public function handle(int $conversationId, int $userId, bool $pinned): void
    {
        DB::update(
            'UPDATE participants
                SET pinned = :pinned, updated_at = now()
              WHERE conversation_id = :cid AND user_id = :uid',
            ['pinned' => $pinned, 'cid' => $conversationId, 'uid' => $userId],
        );

        ConversationChanged::dispatch($conversationId, [$userId]);
    }
}
