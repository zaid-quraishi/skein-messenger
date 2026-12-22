<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Models\Conversation;

/**
 * Saved Messages is not a type, not a flag, and not a special case -- it is the same DM code
 * path with `lo = hi = self`, which the `conversations_dm_pair_ordered` CHECK (`lo <= hi`)
 * admits deliberately.
 *
 * That buys three things for one line: it is race-free for the same reason DM creation is, it
 * produces exactly one participant row because the caller de-duplicates the pair, and every
 * conversation-scoped feature -- send, sync, watermarks, pin, mute -- works on it with no
 * branch anywhere.
 */
final class EnsureSavedMessages
{
    public function __construct(private readonly FindOrCreateDirectConversation $dms) {}

    public function handle(int $userId): Conversation
    {
        return $this->dms->handle($userId, $userId);
    }
}
