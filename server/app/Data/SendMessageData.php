<?php

declare(strict_types=1);

namespace App\Data;

/**
 * Everything the send transaction needs, with the client-controllable and server-derived halves
 * visibly separated.
 */
final readonly class SendMessageData
{
    public function __construct(
        public int $conversationId,
        public int $senderId,
        public ?int $senderDeviceId,
        public string $clientId,
        public mixed $type,
        public mixed $body,
        public mixed $attachmentId = null,
        public mixed $parentMessageId = null,
        public mixed $poll = null,
        public mixed $contact = null,
        public mixed $location = null,
        public mixed $sticker = null,
        public ?string $albumId = null,
    ) {}

    /**
     * The promoter's constructor. The single place a parked row crosses into the send
     * transaction.
     *
     * It reads a `scheduled_messages` row whose every column mirrors its `messages`
     * counterpart, so there is nothing to translate and nothing to default. `attachmentId` is
     * `null` and not carried: the parked row has no `attachment_id` column at all, because an
     * unbound attachment is hard-deleted after `skein.media.orphan_ttl` and a message scheduled
     * for next Tuesday would name bytes reaped on Wednesday.
     */
    public static function fromScheduled(object $row): self
    {
        return new self(
            conversationId: (int) $row->conversation_id,
            senderId: (int) $row->sender_id,
            senderDeviceId: $row->sender_device_id === null ? null : (int) $row->sender_device_id,
            clientId: (string) $row->client_id,
            type: $row->type,
            body: $row->body,
            attachmentId: null,
            parentMessageId: $row->parent_message_id === null ? null : (int) $row->parent_message_id,
            // A scheduled send is text only and is never part of an album.
            albumId: null,
        );
    }
}
