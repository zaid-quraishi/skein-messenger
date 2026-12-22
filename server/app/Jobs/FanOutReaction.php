<?php

declare(strict_types=1);

namespace App\Jobs;

use App\Support\Envelope;
use App\Support\EventLog;
use App\Support\MessageSerialiser;
use App\Support\Presence;
use Carbon\CarbonImmutable;
use Illuminate\Contracts\Queue\ShouldQueue;
use Illuminate\Foundation\Queue\Queueable;
use Illuminate\Support\Facades\Broadcast;
use Illuminate\Support\Facades\DB;

/**
 * Socket fan-out and the push decision for one committed reaction change, in that order, in one
 * job -- `FanOutMessage`'s structure statement for statement: read the subject, read the
 * participants once, broadcast in `channels_per_publish` chunks, then decide the push from the
 * same snapshot.
 *
 *     {"v":1,"t":"reaction.update","cid":"91",
 *      "d":{"message_id":8812,"rev":63,"reactions":[{"user_id":"7","emoji":"👍"}]}}
 */
class FanOutReaction implements ShouldQueue
{
    use Queueable;

    public int $tries = 2;

    public function __construct(
        public readonly int $messageId,
        public readonly int $conversationId,
        public readonly int $actorUserId,
        public readonly bool $isSet,
    ) {
        $this->onQueue('fanout');
    }

    public function handle(): void
    {
        /*
         * The list first, the `rev` SECOND. The order is the ordering property: a react
         * committing between the two reads advances `rev` past the list rather than the other
         * way round, so `rev >= state` holds by construction. Reading them the other way would
         * hand the client a newer list under an older number.
         */
        $reactions = MessageSerialiser::reactionsFor($this->messageId);

        /*
         * NOT `MessageSerialiser::COLUMNS`: this frame is not a message row and must never
         * become one. Three columns, and each has exactly one reader -- `rev` and the id for
         * the frame, `sender_id` for the "never self" condition below.
         */
        $message = DB::selectOne(
            'SELECT id, rev, sender_id FROM messages WHERE id = :id',
            ['id' => $this->messageId],
        );

        if ($message === null) {
            return;
        }

        /*
         * 1. Participants, ONCE. The same array addresses the socket channels and answers
         *    conditions 3 and 4 of the push rule, so a member who left cannot be served by one
         *    and missed by the other -- which is the failure a second SELECT would introduce
         *    silently, since a membership change is a normal event in a group rather than a
         *    rare one.
         *
         * `muted_until` rides along for condition 4 for exactly that reason: a second query for
         * it would be a second moment in time.
         */
        // `u.deleted_at IS NULL` -- see FanOutMessage's identical join for why.
        $participants = DB::select(
            'SELECT p.user_id, p.muted_until
               FROM participants p
               JOIN users u ON u.id = p.user_id AND u.deleted_at IS NULL
              WHERE p.conversation_id = :cid AND p.left_at IS NULL',
            ['cid' => $this->conversationId],
        );

        $userIds = array_map(fn (object $r) => (int) $r->user_id, $participants);

        if ($userIds === []) {
            return;
        }

        /*
         * 2. Broadcast `reaction.update` to every participant INCLUDING the actor, whose other
         *    devices hold the same optimistic chip and reconcile against this list exactly as
         *    any reader does.
         *
         * The list is recipient-independent -- one payload, every channel -- and the reading
         * client derives its own "mine" by comparing `user_id` against its own identity. A
         * per-recipient list would turn one broadcast into one serialisation per member.
         */
        $payload = Envelope::server('reaction.update', $this->conversationId, [
            'message_id' => (int) $message->id,
            'rev' => (int) $message->rev,
            'reactions' => $reactions,
        ]);

        // Chunked for FanOutMessage's reason, in FanOutMessage's words: the Pusher protocol
        // caps one publish at 100 channels, and while the `reverb` driver already chunks
        // internally, the three lines make the guarantee ours rather than an undocumented
        // internal of a third-party class -- and a broadcaster double does not inherit the
        // framework's.
        $perPublish = (int) config('skein.broadcast.channels_per_publish');

        foreach (array_chunk($userIds, $perPublish) as $chunk) {
            Broadcast::connection()->broadcast(
                array_map(fn (int $id) => 'private-user.'.$id, $chunk),
                'reaction.update',
                $payload,
            );
        }

        // A react carries no `client_id` -- there is no trace id on this path, because the
        // operation names an existing message rather than minting one -- so these lines take
        // their own event names rather than joining `fanout.socket` / `fanout.push.queued`
        // with a field missing.
        EventLog::write('fanout.reaction.socket', [
            'message_id' => (int) $message->id,
            'conversation_id' => $this->conversationId,
            'recipients' => count($userIds),
        ]);

        $this->push($message, $participants);
    }

    /** @param  list<object>  $participants  the one snapshot, already read */
    private function push(object $message, array $participants): void
    {
        /*
         * 1. The operation was a SET. A clear wakes nobody: withdrawing a reaction is not news
         *    anyone needs delivered out of band, and a wake for it would spend a recipient's
         *    battery to deliver the absence of news.
         */
        if (! $this->isSet) {
            return;
        }

        $authorId = $message->sender_id === null ? null : (int) $message->sender_id;

        if ($authorId === null || $authorId === $this->actorUserId) {
            return;
        }

        /*
         * 3. The author is still a participant -- straight out of the one snapshot, no second
         *    read. An author who left the conversation is owed nothing, and their devices are
         *    not in `$userIds` either, so they received no frame for this reaction to be a wake
         *    about.
         */
        $author = null;

        foreach ($participants as $row) {
            if ((int) $row->user_id === $authorId) {
                $author = $row;

                break;
            }
        }

        if ($author === null) {
            return;
        }

        if ($author->muted_until !== null && CarbonImmutable::parse($author->muted_until)->isFuture()) {
            return;
        }

        $devices = DB::select(<<<'SQL'
            SELECT id, push_token, socket_connected_at, last_seen_at, revoked_at
              FROM devices
             WHERE user_id = :uid AND revoked_at IS NULL
        SQL, ['uid' => $authorId]);

        foreach ($devices as $device) {
            if ($device->push_token === null) {
                continue;
            }

            if (Presence::rowIsLive($device->socket_connected_at, $device->last_seen_at, $device->revoked_at)) {
                continue;
            }

            /*
             * The same JOB, and that is the whole of the push half of reactions: the same
             * content-free data-only payload, the same shared `collapse_key`, the same
             * `ShouldBeUnique` over (device, conversation), the same `retryUntil`.
             */
            SendPushNotification::dispatch((int) $device->id, $this->conversationId);

            EventLog::write('fanout.reaction.push.queued', [
                'message_id' => (int) $message->id,
                'recipient_device_id' => (int) $device->id,
                'conversation_id' => $this->conversationId,
            ]);
        }
    }
}
