<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\Envelope;
use App\Support\EventLog;
use App\Support\MessageSerialiser;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;

/**
 * The `poll.update` frame.
 *
 * `FanOutReaction` with one whole half removed: there is no push. Nobody is woken for a vote —
 * a poll's tally moving is not an arrival, and a device that is asleep learns about it in the
 * ordinary delta the next time it syncs, which is exactly what the frame's best-effort status
 * means.
 */
class FanOutPoll implements ShouldQueue
{
    use Queueable;

    public int $tries = 2;

    public function __construct(
        public readonly int $messageId,
        public readonly int $conversationId,
    ) {
        $this->onQueue('fanout');
    }

    public function handle(): void
    {
        /*
         * The poll FIRST, the `rev` SECOND. The order is the ordering property, exactly as it
         * is for reactions: a vote committing between the two reads advances `rev` past the
         * tally rather than the other way round, so `rev >= state` holds by construction and
         * the client's stale-frame guard never discards a frame carrying newer state than its
         * number claims.
         */
        $poll = MessageSerialiser::pollFor($this->messageId);

        if ($poll === null) {
            // The poll was deleted between the dispatch and here. Its tombstone rides the
            // ordinary delta; there is no tally left to announce.
            return;
        }

        // NOT `MessageSerialiser::COLUMNS`: this frame is not a message row and must never
        // become one. Two columns, one reader each.
        $message = DB::selectOne(
            'SELECT id, rev FROM messages WHERE id = :id',
            ['id' => $this->messageId],
        );

        if ($message === null) {
            return;
        }

        // `u.deleted_at IS NULL` -- see FanOutMessage's identical join for why.
        $userIds = array_map(
            fn (object $row) => (int) $row->user_id,
            DB::select(
                'SELECT p.user_id
                   FROM participants p
                   JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
                  WHERE p.conversation_id = :cid AND p.left_at IS NULL',
                ['cid' => $this->conversationId],
            ),
        );

        if ($userIds === []) {
            return;
        }

        /*
         * Broadcast to every participant INCLUDING the voter, whose other devices hold the
         * same optimistic state and reconcile against this tally exactly as any reader does.
         *
         * The payload is recipient-independent — one serialisation, every channel — and a
         * reading client derives its own "did I vote" by comparing the voter ids against its
         * own identity, the way the reaction chip already does.
         */
        $payload = Envelope::server('poll.update', $this->conversationId, [
            'message_id' => (int) $message->id,
            'rev' => (int) $message->rev,
            'poll' => $poll,
        ]);

        $perPublish = (int) config('skein.broadcast.channels_per_publish');

        foreach (array_chunk($userIds, $perPublish) as $chunk) {
            Broadcast::connection()->broadcast(
                array_map(fn (int $id) => 'private-user.'.$id, $chunk),
                'poll.update',
                $payload,
            );
        }

        // Its own event name rather than joining `fanout.socket` with a missing field: a vote
        // names an existing message rather than minting one, so there is no `client_id` and no
        // trace id on this path.
        EventLog::write('fanout.poll.socket', [
            'message_id' => (int) $message->id,
            'conversation_id' => $this->conversationId,
            'recipients' => count($userIds),
        ]);
    }
}
