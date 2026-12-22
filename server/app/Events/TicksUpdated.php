<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcast;
use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;

class TicksUpdated implements ShouldBroadcast, ShouldDispatchAfterCommit
{
    use Dispatchable;

    public string $queue = 'fanout';

    public bool $afterCommit = true;

    /**
     * @param  list<int>  $userIds
     * @param  array<string, mixed>  $payload
     */
    public function __construct(
        public readonly int $conversationId,
        public readonly array $userIds,
        public readonly array $payload,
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
        return 'ticks.update';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('ticks.update', $this->conversationId, $this->payload);
    }
}
