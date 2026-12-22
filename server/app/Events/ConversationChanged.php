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
 * `conv.changed` -- a content-free "pull the conversation delta now".
 *
 * It carries no fact. The conversation delta stays the only source of the pin, mute, archive,
 * folder, mark, acceptance and group metadata it announces; this frame only makes that delta
 * arrive now instead of at the next foreground. A client that ignored it would converge on the
 * same state at its next delta, which is what makes it safe to lose.
 */
class ConversationChanged implements ShouldBroadcast, ShouldDispatchAfterCommit
{
    use Dispatchable;

    public string $queue = 'fanout';

    public bool $afterCommit = true;

    /** @param  list<int>  $userIds */
    public function __construct(
        public readonly int $conversationId,
        public readonly array $userIds,
    ) {}

    /** @return list<PrivateChannel|PresenceChannel> */
    public function broadcastOn(): array
    {
        return array_merge(
            array_map(fn (int $id) => new PrivateChannel('user.'.$id), $this->userIds),
            array_map(fn (int $id) => new PresenceChannel('user.'.$id), $this->userIds),
        );
    }

    public function broadcastAs(): string
    {
        return 'conv.changed';
    }

    /**
     * `d` is an empty OBJECT, `{}`, never `[]`: both clients discard a frame whose `d` is not
     * an object before they look at its type. See `Envelope::server()`;
     * `ConversationChangedTest` asserts the bytes.
     *
     * @return array<string, mixed>
     */
    public function broadcastWith(): array
    {
        return Envelope::server('conv.changed', $this->conversationId, new \stdClass);
    }
}
