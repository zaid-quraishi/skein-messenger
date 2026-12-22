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
 * `msg.delete` on every participant's `private-user.{id}`.
 *
 * Dispatched only when a delete actually changed something. A repeat delete of an
 * already-deleted message allocates no `rev` and emits nothing, because waking every device in
 * a conversation to re-sync a change that did not happen is exactly the cost the tombstone
 * model exists to avoid.
 */
class MessageDeleted implements ShouldBroadcast, ShouldDispatchAfterCommit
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
     * `u.deleted_at IS NULL` -- see `FanOutMessage`'s identical join for why.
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
        return 'msg.delete';
    }

    /** @return array<string, mixed> */
    public function broadcastWith(): array
    {
        return Envelope::server('msg.delete', $this->conversationId, $this->payload);
    }
}
