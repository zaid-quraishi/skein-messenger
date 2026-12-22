<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Watermarks\Participants;
use App\Events\ConversationChanged;
use Illuminate\Support\Facades\DB;

final class AcceptConversation
{
    public function handle(int $conversationId, int $userId): void
    {
        DB::transaction(function () use ($conversationId, $userId): void {
            $accepted = DB::update(<<<'SQL'
                UPDATE participants
                   SET accepted_at = now(), updated_at = now()
                 WHERE conversation_id = :cid
                   AND user_id = :uid
                   AND left_at IS NULL
                   AND accepted_at IS NULL
            SQL, ['cid' => $conversationId, 'uid' => $userId]);

            if ($accepted === 0) {
                return;
            }

            DB::update(
                'UPDATE conversations SET updated_at = now() WHERE id = :cid',
                ['cid' => $conversationId],
            );

            ConversationChanged::dispatch($conversationId, Participants::of($conversationId));
        });
    }
}
