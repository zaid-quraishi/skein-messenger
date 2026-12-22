<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcastNow;
use Illuminate\Foundation\Events\Dispatchable;

/**
 * `conn.close` on `device.{id}` (both the `private-` and `presence-` name -- see
 * `MessageDeleted::broadcastOn()`'s identical case for why both).
 *
 * Not redundant with Reverb's `terminate_connections` call: this is the cooperative path, it
 * is instantaneous, and it still works when the Reverb HTTP API is unavailable. Broadcast NOW
 * rather than queued -- a revocation that waits behind a queue backlog is a revoked device
 * that keeps receiving messages.
 */
class ConnectionRevoked implements ShouldBroadcastNow
{
    use Dispatchable;

    public function __construct(
        public readonly int $deviceId,
        public readonly string $reason = 'revoked',
    ) {}

    /** @return list<PrivateChannel|PresenceChannel> */
    public function broadcastOn(): array
    {
        return [
            new PrivateChannel('device.'.$this->deviceId),
            new PresenceChannel('device.'.$this->deviceId),
        ];
    }

    public function broadcastAs(): string
    {
        return 'conn.close';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('conn.close', null, ['reason' => $this->reason]);
    }
}
