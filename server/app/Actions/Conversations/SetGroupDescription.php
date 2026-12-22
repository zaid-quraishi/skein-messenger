<?php

declare(strict_types=1);

namespace App\Actions\Conversations;

use App\Support\GroupDescription;
use App\Support\SystemEvent;

/** Set or clear a group's description. */
final class SetGroupDescription
{
    public function __construct(private readonly MembershipTransaction $transaction) {}

    public function handle(int $conversationId, int $actorId, mixed $description): void
    {
        $description = GroupDescription::normalise($description);

        $this->transaction->run(function (MembershipTransaction $tx) use ($conversationId, $actorId, $description) {
            $tx->event(
                $conversationId,
                SystemEvent::DESCRIPTION_CHANGED,
                $actorId,
                write: fn () => $tx->confirmEditInfo($conversationId, $actorId),
                event: fn () => SystemEvent::descriptionChanged($actorId),
                requiresEditInfo: true,
                set: ['description' => $description],
            );
        });
    }
}
