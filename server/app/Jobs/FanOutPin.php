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
 * The `pin.update` frame — `FanOutPoll` with the poll object swapped for the pin object, and
 * the same two absences: no push (pinning is curation, not conversation) and no delta of its
 * own (the state read at job time is whole).
 *
 * The pin first, the `rev` second — the standing ordering rule, so `rev >= state` holds by
 * construction and the client's stale-frame guard never discards a frame carrying newer state
 * than its number claims.
 */
class FanOutPin implements ShouldQueue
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
        $pin = MessageSerialiser::pinFor($this->messageId);

        $message = DB::selectOne(
            'SELECT id, rev, deleted_at FROM messages WHERE id = :id',
            ['id' => $this->messageId],
        );

        if ($message === null || $message->deleted_at !== null) {
            // Tombstoned between dispatch and here; the delete's own frame and delta carry
            // everything, including the pin's disappearance.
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
         * `pinned` is the OBJECT when pinned and null when not — the frame is a point-in-time
         * answer, so unlike the message row (where absence is the unpinned state and costs no
         * bytes on the 99% of rows), this payload always carries the key: a frame that omitted
         * it on unpin would be indistinguishable from a frame about something else.
         */
        $payload = Envelope::server('pin.update', $this->conversationId, [
            'message_id' => (int) $message->id,
            'rev' => (int) $message->rev,
            'pinned' => $pin,
        ]);

        $perPublish = (int) config('skein.broadcast.channels_per_publish');

        foreach (array_chunk($userIds, $perPublish) as $chunk) {
            Broadcast::connection()->broadcast(
                array_map(fn (int $id) => 'private-user.'.$id, $chunk),
                'pin.update',
                $payload,
            );
        }

        EventLog::write('fanout.pin.socket', [
            'message_id' => (int) $message->id,
            'conversation_id' => $this->conversationId,
            'recipients' => count($userIds),
        ]);
    }
}
