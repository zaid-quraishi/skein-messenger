<?php

declare(strict_types=1);

namespace App\Events;

use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * Dispatched from inside the vote and close transactions, and deliberately not itself broadcast
 * — `ReactionChanged`'s shape, for its reasons.
 *
 * `Jobs\FanOutPoll`, registered in `AppServiceProvider::boot()` beside the reaction one,
 * explicitly rather than by listener auto-discovery.
 */
class PollChanged implements ShouldDispatchAfterCommit
{
    use Dispatchable;

    public function __construct(
        public readonly int $messageId,
        public readonly int $conversationId,
    ) {}
}
