<?php

declare(strict_types=1);

namespace App\Events;

use App\Support\Envelope;
use Illuminate\Broadcasting\PresenceChannel;
use Illuminate\Broadcasting\PrivateChannel;
use Illuminate\Contracts\Broadcasting\ShouldBroadcast;
use Illuminate\Contracts\Events\ShouldDispatchAfterCommit;
use Illuminate\Foundation\Events\Dispatchable;
use Illuminate\Support\Facades\DB;

/**
 * `msg.edit` on every participant's `private-user.{id}`.
 *
 * One publish per participant regardless of how many devices they hold -- that is why
 * conversation events live on a per-user channel rather than a per-device or per-conversation
 * one.
 *
 * The payload goes through `Support\Envelope` so the socket frame and the REST response cannot
 * drift, and it omits `id`: a server-originated frame has no client request to correlate
 * against.
 */
class MessageEdited implements ShouldBroadcast, ShouldDispatchAfterCommit
{
    use Dispatchable;

    public string $queue = 'fanout';

    public bool $afterCommit = true;

    /** @param  array<string, mixed>  $payload */
    public function __construct(
        public readonly int $conversationId,
        public readonly array $payload,
    ) {}

    /**
     * `u.deleted_at IS NULL` and dual channels -- see `MessageDeleted::broadcastOn()`'s
     * identical case for why both.
     *
     * @return list<PrivateChannel|PresenceChannel>
     */
    public function broadcastOn(): array
    {
        $rows = DB::select(
            'SELECT p.user_id
               FROM participants p
               JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
              WHERE p.conversation_id = :cid AND p.left_at IS NULL',
            ['cid' => $this->conversationId],
        );

        return array_merge(
            array_map(fn (object $r) => new PrivateChannel('user.'.$r->user_id), $rows),
            array_map(fn (object $r) => new PresenceChannel('user.'.$r->user_id), $rows),
        );
    }

    public function broadcastAs(): string
    {
        return 'msg.edit';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('msg.edit', $this->conversationId, $this->payload);
    }
}
