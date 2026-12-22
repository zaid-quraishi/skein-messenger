<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Actions\Watermarks\Participants;
use App\Events\ConversationChanged;
use App\Support\GroupTitle;
use App\Support\SystemEvent;

/**
 * Change a group's title. Admin always; any member while the group's `members_can_edit_info`
 * permission is open.
 *
 * The column is written by step 1's own `UPDATE`, so the conversation row is locked exactly
 * once for the whole operation rather than twice. That is also why
 * `CreateSystemMessage::handle()` deliberately does NOT key the title write off the event kind:
 * minting a `title_changed` message and renaming a conversation are two different facts, and
 * only the operation that decided to rename it -- with the authorisation and the validation
 * that decision requires -- may write the column.
 */
final class SetGroupTitle
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, mixed $title): void
    {
        $title = GroupTitle::normalise($title);

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $title) {
            $tx->event(
                $conversationId,
                SystemEvent::TITLE_CHANGED,
                $actorId,
                write: fn () => $tx->confirmEditInfo($conversationId, $actorId),
                event: fn () => SystemEvent::titleChanged($actorId, $title),
                requiresEditInfo: true,
                set: ['title' => $title],
            );

            ConversationChanged::dispatch($conversationId, Participants::of($conversationId));
        });
    }
}
