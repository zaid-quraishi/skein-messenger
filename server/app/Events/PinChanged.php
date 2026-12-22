<?php

declare(strict_types=1);

namespace App\Events;

use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * Dispatched from inside the pin transaction; not itself broadcast — `PollChanged`'s shape, for
 * the chain of reasons that starts at `ReactionChanged`.
 *
 * The frame its listener emits is pure latency: the pin allocated a `rev`, so a device that
 * never sees the frame converges through the ordinary delta. What the frame buys is the pin bar
 * appearing while the conversation is open.
 */
class PinChanged implements ShouldDispatchAfterCommit
{
    use Dispatchable;

    public function __construct(
        public readonly int $messageId,
        public readonly int $conversationId,
    ) {}
}
