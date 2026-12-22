<?php

declare(strict_types=1);

namespace App\Events;

use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * Dispatched from inside the react transaction, and deliberately not itself broadcast --
 * `MessageCreated`'s shape, for `MessageCreated`'s reasons.
 *
 * `Jobs\FanOutReaction`, registered in `AppServiceProvider::boot()` beside the `MessageCreated`
 * one -- explicitly rather than by listener auto-discovery, for the reason its sibling gives.
 */
class ReactionChanged implements ShouldDispatchAfterCommit
{
    use Dispatchable;

    public function __construct(
        public readonly int $messageId,
        public readonly int $conversationId,
        public readonly int $actorUserId,
        public readonly bool $isSet,
    ) {}
}
