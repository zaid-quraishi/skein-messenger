<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;

/**
 * Archiving lives on the acting user's own participant row, so it is invisible to every other
 * participant by construction rather than by a filter someone has to remember.
 *
 * A conversation is archived for a user if and only if their `archived_at` is not null.
 * Archiving writes the instant of the request; unarchiving writes NULL. Nothing else writes the
 * column: a new message, an edit, a deletion or a reaction does not un-archive, and the send
 * path neither reads nor writes it.
 */
final class SetArchived
{
    public function handle(int $conversationId, int $userId, bool $archived): void
    {
        DB::update(<<<'SQL'
            UPDATE participants
               SET archived_at = CASE WHEN CAST(:archived AS boolean) THEN now() ELSE NULL END,
                   updated_at  = now()
             WHERE conversation_id = :cid AND user_id = :uid
        SQL, ['archived' => $archived, 'cid' => $conversationId, 'uid' => $userId]);

        ConversationChanged::dispatch($conversationId, [$userId]);
    }
}
