<?php

declare(strict_types=1);

namespace App\Actions\Scheduling;

use App\Exceptions\ApiException;
use App\Support\BodyNormaliser;
use App\Support\ConversationGate;
use App\Support\ErrorCode;
use App\Support\EventLog;
use App\Support\Present;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;

/**
 * The park.
 *
 * It writes one row and touches nothing else. No `last_seq`, no `last_rev`, no
 * `last_message_at`, no `last_message_preview`, no `last_message_sender_id`, no participant
 * watermark, no `MessageCreated`, no fan-out, no push. A parked message is not a message: it
 * lives in `scheduled_messages`, has no `seq` and no `rev`, and has no representation in
 * `MessageSerialiser`, `FetchMessageDelta`, the contiguity check or `assertConverged`. The
 * single place the two worlds touch is `SendMessage::handle()`, called by the promoter.
 */
final class ScheduleMessage
{
    public function __construct(private readonly ConversationGate $gate) {}

    /**
     * @return array{parked: bool, d: array{client_id: string, scheduled_at: ?string, conversation_id: int}}
     */
    public function handle(
        int $userId,
        ?int $senderDeviceId,
        mixed $conversationId,
        string $clientId,
        mixed $type,
        mixed $body,
        mixed $attachmentId,
        mixed $parentMessageId,
        string $scheduledAt,
    ): array {
        $conversation = $this->gate->participation($userId, $conversationId);
        $cid = (int) $conversation->id;

        $existing = $this->probe($userId, $clientId);

        if ($existing !== null) {
            return $this->ack($clientId, $existing, parked: false);
        }

        $body = BodyNormaliser::normalise($this->refuseNonText($type, $attachmentId, $body));
        $parent = $this->parentOf($parentMessageId, $cid);

        try {
            $row = DB::selectOne(<<<'SQL'
                INSERT INTO scheduled_messages
                    (conversation_id, sender_id, sender_device_id, client_id,
                     type, body, parent_message_id, scheduled_at, created_at)
                VALUES
                    (:cid, :sender, :device, CAST(:client_id AS uuid),
                     'text', :body, :parent, CAST(:scheduled_at AS timestamptz), now())
                RETURNING conversation_id, scheduled_at
            SQL, [
                'cid' => $cid,
                'sender' => $userId,
                'device' => $senderDeviceId,
                'client_id' => $clientId,
                'body' => $body,
                'parent' => $parent,
                'scheduled_at' => $scheduledAt,
            ]);
        } catch (UniqueConstraintViolationException) {
            /*
             * Two parks of one `client_id` in flight at once both pass the probe and both
             * reach the insert. The loser blocks on the winner's transaction id and sees
             * `23505` only after the winner COMMITS, so by the time this runs the original row
             * is committed and readable and there is no window requiring a retry loop --
             * `SendMessage`'s `recoverFromDuplicate()` argument, one table over.
             */
            $raced = $this->probe($userId, $clientId);

            if ($raced === null) {
                throw ApiException::of(ErrorCode::ServerError);
            }

            return $this->ack($clientId, $raced, parked: false);
        }

        EventLog::write('sched.parked', [
            'client_id' => $clientId,
            'sender_id' => $userId,
            'device_id' => $senderDeviceId,
            'conversation_id' => $cid,
        ]);

        return $this->ack($clientId, $row, parked: true);
    }

    private function probe(int $senderId, string $clientId): ?object
    {
        return DB::selectOne(<<<'SQL'
            SELECT conversation_id, scheduled_at
              FROM scheduled_messages
             WHERE sender_id = :me AND client_id = CAST(:client_id AS uuid)
        SQL, ['me' => $senderId, 'client_id' => $clientId]);
    }

    /**
     * `text` only, and the refusals borrow `SendMessage::type()`'s vocabulary so a client
     * reads one field name for one mistake on both paths.
     *
     * An omitted type is `text`, as it is on the send path. A `text` send naming an attachment
     * is refused there and is refused here identically -- there is no column on the parked row
     * for it to have been written to, so accepting it would silently discard the reference.
     */
    private function refuseNonText(mixed $type, mixed $attachmentId, mixed $body): mixed
    {
        if ($type !== null && $type !== '' && $type !== 'text') {
            throw ApiException::validation(['type' => ['unsupported']]);
        }

        if ($attachmentId !== null && $attachmentId !== '') {
            throw ApiException::validation(['attachment_id' => ['not_permitted']]);
        }

        return $body;
    }

    /** `SendMessage::parentOf`'s rule, applied at park time. */
    private function parentOf(mixed $parentMessageId, int $conversationId): ?int
    {
        if ($parentMessageId === null || $parentMessageId === '') {
            return null;
        }

        if (! is_int($parentMessageId)
            && ! (is_string($parentMessageId) && ctype_digit($parentMessageId))) {
            throw ApiException::validation(['parent_message_id' => ['not_in_conversation']]);
        }

        $parent = (int) $parentMessageId;

        $row = DB::selectOne(
            'SELECT 1 FROM messages WHERE id = :parent AND conversation_id = :cid',
            ['parent' => $parent, 'cid' => $conversationId],
        );

        if ($row === null) {
            throw ApiException::validation(['parent_message_id' => ['not_in_conversation']]);
        }

        return $parent;
    }

    /**
     * The three keys, identical on the 202 and the 200. `conversation_id` comes from the
     * STORED row rather than the path, so a replay submitted against a different conversation
     * describes the row that exists -- `SendMessage`'s dedupe rule, one table over.
     *
     * @return array{parked: bool, d: array{client_id: string, scheduled_at: ?string, conversation_id: int}}
     */
    private function ack(string $clientId, object $row, bool $parked): array
    {
        return [
            'parked' => $parked,
            'd' => [
                'client_id' => $clientId,
                'scheduled_at' => Present::stamp($row->scheduled_at),
                'conversation_id' => (int) $row->conversation_id,
            ],
        ];
    }
}
