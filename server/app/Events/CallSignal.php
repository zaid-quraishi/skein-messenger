<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcastNow;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * One event class for all four call frames (`call.offer`, `call.answer`, `call.ice`,
 * `call.end`) — the frames differ only in `t` and `d`, and a class per frame would be four
 * copies of this file.
 *
 * `ShouldBroadcastNow`, like `ConnectionRevoked` and unlike the message fan-out: a ring that
 * waits behind a queue backlog is a call that gets answered by voicemail-nobody-has. Signalling
 * is latency-critical and carries no state the `calls` row does not already hold, so losing one
 * to a Reverb hiccup degrades to the client re-reading the row, never to corruption.
 */
class CallSignal implements ShouldBroadcastNow
{
    use Dispatchable;

    /**
     * @param  list<int>  $userIds
     * @param  array<string, mixed>  $d
     */
    public function __construct(
        public readonly string $t,
        public readonly array $userIds,
        public readonly int $conversationId,
        public readonly array $d,
    ) {}

    /**
     * Dual channels -- see `MessageDeleted::broadcastOn()`'s identical case for why both.
     *
     * @return list<PrivateChannel|PresenceChannel>
     */
    public function broadcastOn(): array
    {
        $ids = array_values(array_unique($this->userIds));

        return array_merge(
            array_map(fn (int $id) => new PrivateChannel('user.'.$id), $ids),
            array_map(fn (int $id) => new PresenceChannel('user.'.$id), $ids),
        );
    }

    public function broadcastAs(): string
    {
        return $this->t;
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server($this->t, $this->conversationId, $this->d);
    }
}
