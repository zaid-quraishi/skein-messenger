<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\Envelope;
use App\Support\EventLog;
use App\Support\MessageSerialiser;
use App\Support\Presence;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;

/**
 * Socket fan-out and the push decision, in that order, in one job.
 *
 * They live together because "the fan-out decision is a snapshot" has to be a single moment in
 * time: the participant list and the device liveness must be read together, or a device that
 * connected between the two reads gets both a socket frame and a push, and one that
 * disconnected gets neither.
 *
 * The push decision happens here, not inside the push job.
 */
class FanOutMessage implements ShouldQueue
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
        // The column list is MessageSerialiser's, not this file's: it and FetchMessageDelta
        // held two identical hand-written lists that nothing kept in agreement, and a
        // serialiser cannot emit a column nobody fetched.
        $columns = MessageSerialiser::COLUMNS;

        $message = DB::selectOne(<<<SQL
            SELECT {$columns}
              FROM messages WHERE id = :id
        SQL, ['id' => $this->messageId]);

        if ($message === null) {
            return;
        }

        $participants = DB::select(
            'SELECT p.user_id, p.accepted_at
               FROM participants p
               JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
              WHERE p.conversation_id = :cid AND p.left_at IS NULL',
            ['cid' => $this->conversationId],
        );

        $userIds = array_map(fn (object $r) => (int) $r->user_id, $participants);

        if ($userIds === []) {
            return;
        }

        /* The message-request gate's push half. */
        $unaccepted = [];

        foreach ($participants as $row) {
            if ($row->accepted_at === null) {
                $unaccepted[(int) $row->user_id] = true;
            }
        }

        $payload = Envelope::server('msg.new', $this->conversationId, MessageSerialiser::one($message));

        /*
         * Chunked, because the Pusher protocol caps one publish at 100 channels and a
         * 500-member group is five times that.
         */
        $perPublish = (int) config('skein.broadcast.channels_per_publish');

        foreach (array_chunk($userIds, $perPublish) as $chunk) {
            Broadcast::connection()->broadcast(
                array_map(fn (int $id) => 'private-user.'.$id, $chunk),
                'msg.new',
                $payload,
            );
        }

        // client_id is the trace id: every server hop carries it so `grep <client_id>` returns
        // the whole path from compose to delivery. A request id would change on retry, and
        // with an offline outbox the retry IS the story.
        EventLog::write('fanout.socket', [
            'client_id' => $message->client_id,
            'message_id' => (int) $message->id,
            'conversation_id' => $this->conversationId,
            'recipients' => count($userIds),
        ]);

        /*
         * 3. A system message stops here: broadcast on the socket, NO push.
         *
         * After the socket fan-out and before the push decision, exactly.
         */
        if ($message->type === 'system') {
            return;
        }

        // 4. Snapshot liveness over the non-revoked devices of those users.
        $devices = DB::select(<<<'SQL'
            SELECT id, user_id, push_token, socket_connected_at, last_seen_at, revoked_at
              FROM devices
             WHERE user_id = ANY(CAST(:ids AS bigint[])) AND revoked_at IS NULL
        SQL, ['ids' => '{'.implode(',', $userIds).'}']);

        // 5. Push only to devices with no live socket, holding a token, that are not the
        //    sending device itself.
        foreach ($devices as $device) {
            if ($device->push_token === null) {
                continue;
            }

            /*
             * The request gate, and it is a DELIBERATE ASYMMETRY WITH MUTE -- read
             * `FanOutReaction`'s step 4 before touching either. This job does not check
             * `muted_until`, because a message wake serves CONVERGENCE as well as notification
             * and suppressing it would leave a muted conversation un-synced until the next
             * foreground. That argument does not extend here: the point of a request is that a
             * stranger cannot make a phone light up, so the wake is exactly what must not
             * happen, and convergence is unharmed because the socket frame above already
             * delivered and a foreground sync picks the request up like any other row.
             */
            if (isset($unaccepted[(int) $device->user_id])) {
                continue;
            }

            if ((int) $device->id === (int) $message->sender_device_id) {
                continue;
            }

            if (Presence::rowIsLive($device->socket_connected_at, $device->last_seen_at, $device->revoked_at)) {
                continue;
            }

            // The client_id is carried purely as a trace field. The job is ShouldBeUnique over
            // (device, conversation) for 20 seconds, so a burst collapses into one wake -- and
            // the client_id recorded is therefore the one that CAUSED this wake, not the only
            // message it will end up delivering. That is exactly what the triage tree needs:
            // "the push that should have woken this device for this send" is the question being
            // asked at 2am.
            SendPushNotification::dispatch(
                (int) $device->id,
                $this->conversationId,
                $message->client_id,
            );

            EventLog::write('fanout.push.queued', [
                'client_id' => $message->client_id,
                'message_id' => (int) $message->id,
                'recipient_device_id' => (int) $device->id,
                'conversation_id' => $this->conversationId,
            ]);
        }
    }
}
