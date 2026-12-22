<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;

/**
 * Muting is one nullable timestamp and nothing else.
 *
 * An indefinite mute is a far-future `muted_until`, not a second boolean: two fields
 * expressing one fact is two fields that can disagree. Unmuting is `null`.
 *
 * Expiry is evaluated by comparison wherever the value is read -- the badge query, the
 * serialiser, the push decision. There is no sweep, no scheduled job and no timer, so a
 * `muted_until` that has passed behaves as unmuted the instant it passes even though the
 * stored value is untouched.
 */
final class SetMuted
{
    public function handle(int $conversationId, int $userId, ?string $mutedUntil): void
    {
        DB::update(
            'UPDATE participants
                SET muted_until = CAST(:muted AS timestamptz), updated_at = now()
              WHERE conversation_id = :cid AND user_id = :uid',
            ['muted' => $mutedUntil, 'cid' => $conversationId, 'uid' => $userId],
        );

        ConversationChanged::dispatch($conversationId, [$userId]);
    }
}
