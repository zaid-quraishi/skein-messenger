<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcast;
use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * `read.update` -- a latency accelerator over the same fact the conversation delta carries
 * durably. Losing it costs a second of lag, never correctness.
 *
 * The recipient list is explicit rather than "all participants", because some reads are the
 * reader's business alone. A DM read publishes to every participant INCLUDING the reader, so
 * their other devices clear the unread state too -- or to the reader alone when receipts are
 * withheld.
 */
class ReadUpdated implements ShouldBroadcast, ShouldDispatchAfterCommit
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
        return 'read.update';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('read.update', $this->conversationId, $this->payload);
    }
}
