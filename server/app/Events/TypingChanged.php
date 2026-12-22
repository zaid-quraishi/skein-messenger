<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcastNow;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * `ShouldBroadcastNow`, not queued: a typing indicator that arrives after the message it was
 * predicting is worse than no indicator at all.
 *
 * Relayed to the OTHER participants' channels only, never echoed to the originator's own
 * devices -- a phone that shows "you are typing" is a bug. The server holds no timer and
 * persists nothing anywhere; expiry is entirely a client-side local timeout.
 */
class TypingChanged implements ShouldBroadcastNow
{
    use Dispatchable;

    /** @param  list<int>  $userIds */
    public function __construct(
        public readonly int $conversationId,
        public readonly array $userIds,
        public readonly int $actorId,
        public readonly bool $on,
    ) {}

    /**
     * Dual channels -- see `MessageDeleted::broadcastOn()`'s identical case for why both.
     *
     * @return list<PrivateChannel|PresenceChannel>
     */
    public function broadcastOn(): array
    {
        return array_merge(
            array_map(fn (int $id) => new PrivateChannel('user.'.$id), $this->userIds),
            array_map(fn (int $id) => new PresenceChannel('user.'.$id), $this->userIds),
        );
    }

    public function broadcastAs(): string
    {
        return 'typing';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('typing', $this->conversationId, [
            'user_id' => $this->actorId,
            'on' => $this->on,
        ]);
    }
}
