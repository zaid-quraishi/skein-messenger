<?php

declare(strict_types=1);

namespace App\Actions\Messaging;

use App\Data\SendMessageData;
use App\Events\MessageCreated;
use App\Exceptions\ApiException;
use App\Jobs\UnfurlLink;
use App\Support\BodyNormaliser;
use App\Support\ErrorCode;
use App\Support\EventLog;
use App\Support\Mentions;
use App\Support\MessageSerialiser;
use App\Support\Present;
use App\Support\Preview;
use App\Support\StrangerBudget;
use Illuminate\Database\UniqueConstraintViolationException;
use Illuminate\Support\Facades\DB;

/**
 * Sending a message, in one transaction.
 *
 * The conversation row is locked first, by the UPDATE that hands out `seq` and `rev`. Both are
 * columns and not sequences, so a refused or duplicate send rolls them back and leaves no gap.
 * Retries carry the same `client_id` and get the first answer back. "No such conversation", "not
 * a member" and "blocked" are the same 404, decided by that same statement.
 *
 * Every transaction that locks more than one of these takes them in this order:
 * `conversations`, `participants`, `messages`, then `attachments` or `reactions`.
 */
final class SendMessage
{
    /**
     * Which attachment kinds each governed type may bind. The attachment's kind is fixed at
     * creation and is the authority on what the message contains.
     *
     * @var array<string, list<string>>
     */
    private const KINDS = [
        'media' => ['image', 'video', 'document'],
        'voice' => ['voice'],
    ];

    private const STRUCTURED = ['poll', 'contact', 'location', 'sticker'];

    /** @return array{deduped: bool, cid: int, d: array<string, mixed>} */
    public function handle(SendMessageData $data): array
    {
        $started = hrtime(true);

        EventLog::write('msg.received', [
            'client_id' => $data->clientId,
            'sender_id' => $data->senderId,
            'device_id' => $data->senderDeviceId,
            'conversation_id' => $data->conversationId,
        ]);

        /*
         * Step 0 -- the dedupe probe. Outside any transaction, taking no lock, before
         * authorisation and before body validation.
         *
         * A hit returns the original acknowledgement and nothing else happens: no transaction,
         * no lock, no counter increment, no denormalisation write, no broadcast, no push. The
         * returned `cid` is the ORIGINAL message's conversation, not the one the retry named --
         * which is what makes "same client_id resubmitted against a different conversation"
         * return the original ack and create nothing in the second.
         */
        $existing = $this->probe($data->senderId, $data->clientId);

        if ($existing !== null) {
            EventLog::write('msg.deduped', [
                'client_id' => $data->clientId,
                'sender_id' => $data->senderId,
                'device_id' => $data->senderDeviceId,
                'conversation_id' => (int) $existing->conversation_id,
                'message_id' => (int) $existing->id,
                'seq' => (int) $existing->seq,
                'tx_ms' => self::elapsed($started),
            ]);

            return $this->ack($data->clientId, $existing, deduped: true);
        }

        [$type, $attachmentId] = $this->type($data->type, $data->attachmentId);

        $body = match ($type) {
            // A contact card and a location carry no body at all — the card IS the content and
            // the location's text is its label — so they take the voice rule: absence
            // accepted, anything else refused.
            'voice', 'contact', 'location', 'sticker' => $this->refuseVoiceBody($data->body),
            'media' => BodyNormaliser::caption($data->body),
            default => BodyNormaliser::normalise($data->body),
        };

        /*
         * The structured payload, validated before the transaction opens. Nothing here reads
         * the database, so there is no reason to hold a lock while deciding whether twelve
         * option strings are acceptable -- the same argument that keeps body normalisation out
         * here.
         */
        $poll = $type === 'poll' ? $this->poll($data->poll, $body) : null;
        $contactUserId = $type === 'contact' ? $this->contact($data->contact, $data->senderId) : null;
        $location = $type === 'location' ? $this->location($data->location) : null;
        $stickerId = $type === 'sticker' ? $this->sticker($data->sticker) : null;

        /*
         * The preview needs the attachment's kind, and step 1 of the transaction writes the
         * preview -- so the kind has to be in hand before the transaction opens, while the
         * binding itself cannot happen until after the insert. One unlocked primary-key lookup
         * resolves that, and it is sound for a reason that does not generalise to the other
         * three checks: `kind` is fixed when the attachment is created and never changes,
         * whereas `message_id`, `evicted_at` and the 24-hour window are all mutable and are
         * therefore tested inside the transaction, in the guarded write, where a reclamation or
         * a bind committing between a read and a write cannot slip past.
         */
        $attachmentInfo = $attachmentId === null ? null : $this->kindOf($attachmentId, $data->senderId);
        $kind = $attachmentInfo['marker'] ?? null;

        /*
         * A frameless image is drawn as a sticker and a sticker has no caption: neither client
         * offers the chance, and this is the refusal that stops a caption arriving anyway.
         */
        if ($attachmentInfo !== null && $attachmentInfo['borderless'] && $body !== null) {
            throw ApiException::validation(['body' => ['not_permitted']]);
        }

        if ($kind === null && in_array($type, ['contact', 'location', 'sticker'], true)) {
            $kind = $type;
        }

        $preview = $kind === null ? Preview::of((string) $body) : Preview::forKind($kind, $body);

        // The reply's parent. The second unlocked probe establishing an IMMUTABLE fact,
        // standing beside `kindOf()` for the same reason and under the same house rule -- see
        // `parentOf()`.
        $parentMessageId = $this->parentOf($data->parentMessageId, $data->conversationId);

        try {
            $message = DB::transaction(function () use ($data, $type, $body, $preview, $attachmentId, $parentMessageId, $poll, $contactUserId, $location, $stickerId) {
                /*
                 * Step 1 -- authorise, allocate both counters, and denormalise, in one
                 * statement holding one lock.
                 *
                 * Authorisation and allocation being the same statement is not an accident:
                 * zero rows means the conversation does not exist, or the sender is not a
                 * participant, or a block stands between the two users of a DM -- and the
                 * handler cannot tell which.
                 */
                $allocation = DB::selectOne(<<<'SQL'
                    UPDATE conversations c
                       SET last_seq               = c.last_seq + 1,
                           last_rev               = c.last_rev + 1,
                           last_message_at        = now(),
                           last_message_preview   = :preview,
                           last_message_sender_id = :sender,
                           updated_at             = now()
                     WHERE c.id = :cid
                       AND EXISTS (SELECT 1 FROM participants p
                                    WHERE p.conversation_id = c.id
                                      AND p.user_id = :sender2
                                      AND p.left_at IS NULL)
                       AND NOT EXISTS (SELECT 1
                                         FROM participants other
                                         JOIN blocks b
                                           ON (b.blocker_id = other.user_id AND b.blocked_id = :sender3)
                                           OR (b.blocker_id = :sender4 AND b.blocked_id = other.user_id)
                                        WHERE other.conversation_id = c.id
                                          AND other.user_id <> :sender5
                                          AND other.left_at IS NULL
                                          AND c.type = 'dm')
                       AND (c.type <> 'group'
                            OR c.members_can_send
                            OR EXISTS (SELECT 1 FROM participants adm
                                        WHERE adm.conversation_id = c.id
                                          AND adm.user_id = :sender6
                                          AND adm.role = 'admin'
                                          AND adm.left_at IS NULL))
                       AND EXISTS (SELECT 1 FROM users u
                                    WHERE u.id = :sender7 AND u.deleted_at IS NULL)
                    RETURNING c.last_seq AS seq, c.last_rev AS rev, c.disappear_seconds
                SQL, [
                    'preview' => $preview,
                    'sender' => $data->senderId,
                    'cid' => $data->conversationId,
                    'sender2' => $data->senderId,
                    'sender3' => $data->senderId,
                    'sender4' => $data->senderId,
                    'sender5' => $data->senderId,
                    'sender6' => $data->senderId,
                    'sender7' => $data->senderId,
                ]);

                if ($allocation === null) {
                    $announcement = DB::selectOne(<<<'SQL'
                        SELECT 1 AS refused
                          FROM conversations c
                          JOIN participants p
                            ON p.conversation_id = c.id AND p.user_id = :me AND p.left_at IS NULL
                         WHERE c.id = :cid AND c.type = 'group'
                           AND NOT c.members_can_send AND p.role <> 'admin'
                    SQL, ['me' => $data->senderId, 'cid' => $data->conversationId]);

                    if ($announcement !== null) {
                        throw ApiException::validation(['conversation' => ['admins_only']]);
                    }

                    throw ApiException::notFound();
                }

                /*
                 * Step 2 -- insert at the allocated (seq, rev). Raw, not Eloquent: no
                 * SELECT-then-UPDATE and no model events fire inside the lock window. `now()`
                 * is the transaction timestamp, identical to statement 1, so
                 * `messages.created_at` and `conversations.last_message_at` are bit-identical
                 * with no application clock involved.
                 *
                 * `now()` carries microseconds; `messages.created_at` is `timestamptz(3)` and
                 * drops them on the way in. That is load bearing, not tidiness.
                 */
                $message = DB::selectOne(<<<'SQL'
                    INSERT INTO messages
                        (conversation_id, sender_id, sender_device_id, client_id,
                         seq, rev, type, body, parent_message_id, album_id, created_at)
                    VALUES
                        (:cid, :sender, :device, CAST(:client_id AS uuid),
                         :seq, :rev, :type, :body, :parent, CAST(:album_id AS uuid), now())
                    RETURNING id, conversation_id, seq, rev, type, album_id, created_at
                SQL, [
                    'cid' => $data->conversationId,
                    'sender' => $data->senderId,
                    'device' => $data->senderDeviceId,
                    'client_id' => $data->clientId,
                    'seq' => $allocation->seq,
                    'rev' => $allocation->rev,
                    'type' => $type,
                    'body' => $body,
                    'parent' => $parentMessageId,
                    'album_id' => $data->albumId,
                ]);

                /*
                 * Step 2b -- the expiry stamp. One row when the conversation's timer is on,
                 * nothing when it is off, and IMMUTABLE either way: the timer AT send governs
                 * this message forever, so there is no update path and no re-stamp. Computed
                 * from the row's own stored `created_at` (post-coercion), so the arithmetic the
                 * sweep runs is over the same milliseconds every device was told about.
                 */
                if ($allocation->disappear_seconds !== null) {
                    DB::insert(<<<'SQL'
                        INSERT INTO message_expiries (message_id, expires_at)
                        SELECT m.id, m.created_at + make_interval(secs => :secs)
                          FROM messages m
                         WHERE m.id = :mid
                    SQL, [
                        'secs' => (int) $allocation->disappear_seconds,
                        'mid' => $message->id,
                    ]);
                }

                /*
                 * Step 3 -- the sender has read their own message. Not optional: unread is
                 * `last_seq - last_read_seq`, so without this every send would immediately show
                 * the sender one unread on every one of their devices. The guard makes it a
                 * no-op rather than a regression when the watermark is already ahead.
                 */
                DB::update(<<<'SQL'
                    UPDATE participants
                       SET last_read_seq      = :seq,
                           last_read_at       = now(),
                           last_delivered_seq = :seq2,
                           last_delivered_at  = now(),
                           accepted_at        = COALESCE(accepted_at, now()),
                           marked_unread      = false,
                           updated_at         = now()
                     WHERE conversation_id = :cid AND user_id = :sender
                       AND last_read_seq < :seq3
                SQL, [
                    'seq' => $allocation->seq,
                    'seq2' => $allocation->seq,
                    'cid' => $data->conversationId,
                    'sender' => $data->senderId,
                    'seq3' => $allocation->seq,
                ]);

                /*
                 * Step 3b -- the sender's draft is spent. Same row as step 3, same statement
                 * group, so a message that exists and a composer that still holds its text
                 * cannot be two separate outcomes: either both happened or neither did. Without
                 * this, sending from the phone would leave the desk showing the sent sentence
                 * as an unsent draft until the user typed over it -- and the desk would then
                 * PUT that stale text back, resurrecting it on the phone.
                 */
                DB::update(<<<'SQL'
                    UPDATE participants
                       SET draft            = NULL,
                           draft_updated_at = now(),
                           draft_cleared_at = now(),
                           updated_at       = now()
                     WHERE conversation_id = :cid AND user_id = :sender
                SQL, [
                    'cid' => $data->conversationId,
                    'sender' => $data->senderId,
                ]);

                /*
                 * Step 4 -- the binding, and the transaction's guarded write. Zero rows rolls
                 * steps 1 to 3 back, which returns the allocation: a refused media send
                 * consumes no `seq`, leaves `last_seq`, `last_message_at`,
                 * `last_message_preview` and `last_message_sender_id` exactly as they were, and
                 * leaves the attachment unbound and still bindable. Step 3b rolls back with
                 * them, which is the outcome the user wants: a send that was refused has not
                 * been sent, so their words are still in the composer and still on their other
                 * devices.
                 */
                if ($attachmentId !== null) {
                    $bound = DB::update(<<<'SQL'
                        UPDATE attachments
                           SET message_id = :mid
                         WHERE id          = :aid
                           AND uploader_id = :me
                           AND message_id  IS NULL
                           AND evicted_at  IS NULL
                           AND created_at  > now() - CAST(:ttl AS interval)
                           AND kind = ANY(CAST(:kinds AS varchar[]))
                    SQL, [
                        'mid' => $message->id,
                        'aid' => $attachmentId,
                        'me' => $data->senderId,
                        'ttl' => (string) config('skein.media.orphan_ttl'),
                        'kinds' => self::kindsFor($type),
                    ]);

                    if ($bound === 0) {
                        $this->refuseBinding($attachmentId, $data->senderId, $type);
                    }
                }

                /*
                 * Step 4b -- the structured payload. Same position in the transaction as the
                 * binding and for the same reason: a refused payload must roll steps 1 to 3
                 * back, so a poll whose options do not validate consumes no `seq` and leaves
                 * the chat-list denormalisation untouched.
                 *
                 * It is written after the message insert because it references `messages(id)`,
                 * which is the one ordering constraint here -- unlike the binding, whose
                 * ordering is about the guarded write.
                 */
                if ($poll !== null) {
                    DB::insert(<<<'SQL'
                        INSERT INTO polls (message_id, options, multi)
                        VALUES (:mid, CAST(:options AS jsonb), :multi)
                    SQL, [
                        'mid' => $message->id,
                        'options' => json_encode($poll['options'], JSON_THROW_ON_ERROR | JSON_UNESCAPED_UNICODE),
                        'multi' => $poll['multi'],
                    ]);
                }

                /*
                 * Step 4c -- the mentions. Resolved against CURRENT participants inside the
                 * transaction, because participation is mutable and "who was mentioned" must be
                 * decided against the roster the send itself was authorised against, not a
                 * snapshot from before the lock.
                 *
                 * A `text` body only: a poll's question naming a handle is a question, not a
                 * summons, and a caption rides an attachment the mention semantics were never
                 * specified for. Widening later is one condition; narrowing back would be a
                 * wire change.
                 */
                if ($type === 'text') {
                    foreach (Mentions::resolve((int) $message->conversation_id, Mentions::candidates($body)) as $userId) {
                        DB::insert(
                            'INSERT INTO message_mentions (message_id, user_id) VALUES (:mid, :uid)',
                            ['mid' => $message->id, 'uid' => $userId],
                        );
                    }
                }

                /*
                 * Steps 4d/4e -- the contact and location sidecars, the poll's position for
                 * the poll's reasons. Both were validated before the transaction opened; what
                 * remains failable here is the schema's own bounds, which is the CHECK doing
                 * its job.
                 */
                if ($contactUserId !== null) {
                    DB::insert(
                        'INSERT INTO message_contacts (message_id, user_id) VALUES (:mid, :uid)',
                        ['mid' => $message->id, 'uid' => $contactUserId],
                    );
                }

                if ($location !== null) {
                    DB::insert(<<<'SQL'
                        INSERT INTO message_locations (message_id, lat, lng, label)
                        VALUES (:mid, :lat, :lng, :label)
                    SQL, [
                        'mid' => $message->id,
                        'lat' => $location['lat'],
                        'lng' => $location['lng'],
                        'label' => $location['label'],
                    ]);
                }

                /*
                 * Step 4f -- the sticker reference, the contact's one-row shape: validated
                 * before the transaction opened, the FK is the belt behind it, and it is a
                 * REFERENCE to catalog rather than content -- bytes are stored once and named
                 * by any number of messages.
                 */
                if ($stickerId !== null) {
                    DB::insert(
                        'INSERT INTO message_stickers (message_id, sticker_id) VALUES (:mid, :sid)',
                        ['mid' => $message->id, 'sid' => $stickerId],
                    );
                }

                // afterCommit, so a rolled-back send dispatches nothing with no explicit
                // ordering code anywhere.
                MessageCreated::dispatch((int) $message->id, (int) $message->conversation_id);

                if ($body !== null && (str_contains($body, 'http://') || str_contains($body, 'https://'))) {
                    UnfurlLink::dispatch((int) $message->id)->afterCommit();
                }

                return $message;
            }, attempts: 1);
        } catch (UniqueConstraintViolationException $e) {
            return $this->recoverFromDuplicate($e, $data, $started);
        }

        EventLog::write('msg.committed', [
            'client_id' => $data->clientId,
            'sender_id' => $data->senderId,
            'device_id' => $data->senderDeviceId,
            'conversation_id' => (int) $message->conversation_id,
            'message_id' => (int) $message->id,
            'seq' => (int) $message->seq,
            'rev' => (int) $message->rev,
            'tx_ms' => self::elapsed($started),
        ]);

        return $this->ack($data->clientId, $message, deduped: false);
    }

    /**
     * Two retries of the same `client_id` in flight at once both pass the probe and both reach
     * the insert. The loser blocks on the winner's transaction id and sees `23505` only after
     * the winner COMMITS -- so by the time this runs the original row is committed and
     * readable, and there is no window requiring a retry loop.
     *
     * @return array{deduped: bool, cid: int, d: array<string, mixed>}
     */
    private function recoverFromDuplicate(
        UniqueConstraintViolationException $e,
        SendMessageData $data,
        int|float $started,
    ): array {
        if (! str_contains($e->getMessage(), 'messages_sender_client_unique')) {
            /*
             * A seq or rev collision is impossible if step 1 is correct -- it would mean the
             * conversation's counters disagree with the messages table. It is a data-integrity
             * alarm, not a race, and must NEVER be retried: retrying would paper over the
             * corruption.
             */
            EventLog::critical('msg.counter_collision', [
                'client_id' => $data->clientId,
                'conversation_id' => $data->conversationId,
                'sender_id' => $data->senderId,
            ]);

            throw new ApiException(ErrorCode::ServerError);
        }

        $existing = $this->probe($data->senderId, $data->clientId);

        if ($existing === null) {
            throw new ApiException(ErrorCode::ServerError);
        }

        EventLog::write('msg.deduped', [
            'client_id' => $data->clientId,
            'sender_id' => $data->senderId,
            'device_id' => $data->senderDeviceId,
            'conversation_id' => (int) $existing->conversation_id,
            'message_id' => (int) $existing->id,
            'seq' => (int) $existing->seq,
            'raced' => true,
            'tx_ms' => self::elapsed($started),
        ]);

        return $this->ack($data->clientId, $existing, deduped: true);
    }

    private function probe(int $senderId, string $clientId): ?object
    {
        return DB::selectOne(<<<'SQL'
            SELECT id, conversation_id, seq, rev, created_at, type, album_id
              FROM messages
             WHERE sender_id = :me AND client_id = CAST(:client_id AS uuid)
        SQL, ['me' => $senderId, 'client_id' => $clientId]);
    }

    /**
     * The governed-type gate. A client may send `text`, `media` or `voice`; an omitted type
     * defaults to `text`; `system` and everything else, `call` included, is permanently
     * invalid.
     *
     * Two properties are load-bearing and neither is visible from here.
     *
     * @return array{string, ?int} the type, and the attachment id as an int
     */
    private function type(mixed $type, mixed $attachmentId): array
    {
        if ($type === null || $type === '') {
            $type = 'text';
        }

        if ($type === 'text') {
            if ($attachmentId !== null && $attachmentId !== '') {
                throw ApiException::validation(['attachment_id' => ['not_permitted']]);
            }

            return ['text', null];
        }

        if (in_array($type, self::STRUCTURED, true)) {
            if ($attachmentId !== null && $attachmentId !== '') {
                throw ApiException::validation(['attachment_id' => ['not_permitted']]);
            }

            return [$type, null];
        }

        if (! in_array($type, ['media', 'voice'], true)) {
            throw ApiException::validation(['type' => ['unsupported']]);
        }

        // More than one reference is its own rejection rather than "not an integer", because a
        // client that sent two files in one message has a different bug from one that sent
        // none, and v1 binds exactly one.
        if (is_array($attachmentId)) {
            throw ApiException::validation([
                'attachment_id' => [count($attachmentId) > 1 ? 'too_many' : 'required'],
            ]);
        }

        if (! is_int($attachmentId) && ! (is_string($attachmentId) && ctype_digit($attachmentId))) {
            throw ApiException::validation(['attachment_id' => ['required']]);
        }

        return [$type, (int) $attachmentId];
    }

    /**
     * A poll's payload: 2..12 options, each non-empty and distinct after the same normalisation
     * every other body gets.
     *
     * The lower bound is 2 because a one-option poll is not a poll; the upper is 12 because it
     * is the schema's own bound (`polls_options_bounded`) and the two must agree -- a validator
     * laxer than the CHECK produces a 500 where a 422 belongs, and one stricter silently
     * narrows the product. 100 code points per option is a label, not a message; the body
     * ceiling of 4096 stays where it is and applies to the question.
     *
     * @return array{options: list<string>, multi: bool}
     */
    private function poll(mixed $poll, ?string $body): array
    {
        if ($body === null || $body === '') {
            throw ApiException::validation(['body' => ['required']]);
        }

        if (! is_array($poll)) {
            throw ApiException::validation(['poll' => ['required']]);
        }

        $options = $poll['options'] ?? null;

        if (! is_array($options) || array_is_list($options) === false) {
            throw ApiException::validation(['poll.options' => ['required']]);
        }

        $normalised = [];

        foreach ($options as $option) {
            /*
             * `null` is `blank`, not `invalid`. A client that sends a whitespace-only option
             * never reaches here with a string at all: `TrimStrings` empties it and
             * `ConvertEmptyStringsToNull` nulls it, both before any action runs. Reporting
             * that as a type error would describe the middleware rather than the mistake, so
             * the two spellings of "this option has no text" answer identically.
             */
            if ($option === null) {
                throw ApiException::validation(['poll.options' => ['blank']]);
            }

            if (! is_string($option)) {
                throw ApiException::validation(['poll.options' => ['invalid']]);
            }

            /*
             * `caption()` and not `normalise()`: they are one validator with one bit flipped,
             * and the bit is exactly the one this loop needs. `normalise()` THROWS on a blank
             * string, keyed to `body` -- which would report an unusable option as a problem
             * with the question. `caption()` returns null instead, letting the refusal be
             * raised here against the field the client actually got wrong.
             */
            $clean = BodyNormaliser::caption($option);

            if ($clean === null || $clean === '') {
                throw ApiException::validation(['poll.options' => ['blank']]);
            }

            if (mb_strlen($clean) > 100) {
                throw ApiException::validation(['poll.options' => ['too_long']]);
            }

            if (in_array($clean, $normalised, true)) {
                throw ApiException::validation(['poll.options' => ['duplicate']]);
            }

            $normalised[] = $clean;
        }

        $count = count($normalised);

        if ($count < 2 || $count > 12) {
            throw ApiException::validation([
                'poll.options' => [$count < 2 ? 'too_few' : 'too_many'],
            ]);
        }

        return ['options' => $normalised, 'multi' => (bool) ($poll['multi'] ?? false)];
    }

    /**
     * A sticker send names one catalog row -- `contact()`'s shape on `stickers` instead of
     * `users`: a bare id or `{id}`, and a dangling reference is permanently invalid rather than
     * a 500 at the FK.
     */
    private function sticker(mixed $sticker): int
    {
        $stickerId = is_array($sticker) ? ($sticker['id'] ?? null) : $sticker;

        if (! is_int($stickerId) && ! (is_string($stickerId) && ctype_digit($stickerId))) {
            throw ApiException::validation(['sticker.id' => ['required']]);
        }

        $exists = DB::selectOne('SELECT 1 AS x FROM stickers WHERE id = :id', ['id' => (int) $stickerId]);

        if ($exists === null) {
            throw ApiException::validation(['sticker.id' => ['unknown']]);
        }

        return (int) $stickerId;
    }

    /**
     * A contact card names one user by id: a bare id or `{user_id}`.
     *
     * There is no participant gate, because a card's whole point is introducing somebody
     * who is NOT here. The card is served with that person's profile, though, and ids are
     * sequential, so a stranger's id draws on {@see StrangerBudget} before anything is read
     * about it. An id nobody has, a deleted or unfinished account, and a block in either
     * direction are one refusal.
     */
    private function contact(mixed $contact, int $senderId): int
    {
        $userId = is_array($contact) ? ($contact['user_id'] ?? null) : $contact;

        if (! is_int($userId) && ! (is_string($userId) && ctype_digit($userId))) {
            throw ApiException::validation(['contact.user_id' => ['required']]);
        }

        StrangerBudget::chargeUnlessKnown($senderId, (int) $userId);

        $exists = DB::selectOne(<<<'SQL'
            SELECT 1 AS x
              FROM users u
             WHERE u.id = :id
               AND u.username IS NOT NULL
               AND u.deleted_at IS NULL
               AND NOT EXISTS (
                   SELECT 1 FROM blocks b
                    WHERE (b.blocker_id = :me AND b.blocked_id = u.id)
                       OR (b.blocker_id = u.id AND b.blocked_id = :me2))
        SQL, ['id' => (int) $userId, 'me' => $senderId, 'me2' => $senderId]);

        if ($exists === null) {
            throw ApiException::validation(['contact.user_id' => ['unknown']]);
        }

        return (int) $userId;
    }

    /**
     * A location's payload: a coordinate that is a coordinate, and an optional label under the
     * caption rules.
     *
     * Bounds are the schema's CHECKs mirrored — a validator laxer than the constraint produces
     * a 500 where a 422 belongs. The label goes through `BodyNormaliser::caption`, the one
     * body validator with the emptiness bit relaxed, so a place name obeys the same
     * NFC/control/length rules as any other text on this wire.
     *
     * @return array{lat: float, lng: float, label: string|null}
     */
    private function location(mixed $location): array
    {
        if (! is_array($location)) {
            throw ApiException::validation(['location' => ['required']]);
        }

        $lat = $location['lat'] ?? null;
        $lng = $location['lng'] ?? null;

        if (! is_numeric($lat) || ! is_numeric($lng)) {
            throw ApiException::validation(['location' => ['required']]);
        }

        $lat = (float) $lat;
        $lng = (float) $lng;

        if ($lat < -90.0 || $lat > 90.0 || $lng < -180.0 || $lng > 180.0) {
            throw ApiException::validation(['location' => ['out_of_range']]);
        }

        return [
            'lat' => $lat,
            'lng' => $lng,
            'label' => BodyNormaliser::caption($location['label'] ?? null),
        ];
    }

    /**
     * A `voice` message carries no body at all. `null` and `''` are "no body"; anything else
     * -- including whitespace, which IS a body the sender typed -- is permanently invalid.
     */
    private function refuseVoiceBody(mixed $body): null
    {
        if ($body !== null && $body !== '') {
            throw ApiException::validation(['body' => ['not_permitted']]);
        }

        return null;
    }

    /**
     * The attachment's immutable kind, animated and borderless facts, or one 404 for "no such
     * attachment" and "not yours" alike -- identical in classification and in every field, so
     * naming an id that belongs to someone else never reveals that it exists.
     *
     * @return array{marker: string, borderless: bool}
     */
    private function kindOf(int $attachmentId, int $senderId): array
    {
        $row = DB::selectOne(
            'SELECT kind, animated, borderless FROM attachments WHERE id = :aid AND uploader_id = :me',
            ['aid' => $attachmentId, 'me' => $senderId],
        );

        if ($row === null) {
            throw ApiException::attachmentNotFound();
        }

        return [
            'marker' => match (true) {
                (bool) $row->borderless => 'sticker',
                (bool) $row->animated => 'gif',
                default => (string) $row->kind,
            },
            'borderless' => (bool) $row->borderless,
        ];
    }

    /**
     * The reply's parent: one indexed read, outside the transaction, after the dedupe probe,
     * only when a parent was named.
     *
     * @return ?int the parent's id, or null when the send names none
     */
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
     * The zero-row classifier: one unlocked probe, on the failure path only, so a send that
     * binds pays nothing for it.
     */
    private function refuseBinding(int $attachmentId, int $senderId, string $type): never
    {
        $row = DB::selectOne(<<<'SQL'
            SELECT uploader_id, message_id, evicted_at, kind,
                   created_at <= now() - CAST(:ttl AS interval) AS expired
              FROM attachments
             WHERE id = :aid
        SQL, ['aid' => $attachmentId, 'ttl' => (string) config('skein.media.orphan_ttl')]);

        if ($row === null || (int) $row->uploader_id !== $senderId) {
            throw ApiException::attachmentNotFound();
        }

        if ($row->message_id !== null) {
            throw ApiException::attachmentConflict();
        }

        if ($row->evicted_at !== null) {
            throw ApiException::attachmentEvicted();
        }

        if ($row->expired) {
            throw ApiException::attachmentNotFound();
        }

        if (! in_array($row->kind, self::KINDS[$type], true)) {
            throw ApiException::validation(['attachment_id' => ['kind_mismatch']]);
        }

        /*
         * Unreachable by any state this probe can observe: the write matched nothing while
         * every condition it tests now holds. Something committed between the two, and a
         * conflict is the honest report of a lost race -- an attachment cannot become unbound,
         * un-evicted or younger.
         */
        throw ApiException::attachmentConflict();
    }

    /**
     * The kinds a type may bind, as a Postgres array literal. `media` is the three
     * visual-or-file kinds and `voice` is itself -- the attachment's kind is the authority on
     * what the message contains, and the type must agree with it rather than the other way
     * round.
     */
    private static function kindsFor(string $type): string
    {
        return '{'.implode(',', self::KINDS[$type]).'}';
    }

    /**
     * `d` carries six keys, and seven when the message holds an attachment -- absent entirely
     * for a text send, never `"attachment": null`.
     *
     * It is looked up here rather than handed down from the binding so that the shape does not
     * depend on which path produced the acknowledgement: a 201 first send and the 200 replay of
     * it must be byte-identical, and the replay resolves from the dedupe probe with no binding
     * in sight.
     *
     * @return array{deduped: bool, cid: int, d: array<string, mixed>}
     */
    private function ack(string $clientId, object $message, bool $deduped): array
    {
        $d = [
            'client_id' => $clientId,
            'message_id' => (int) $message->id,
            'seq' => (int) $message->seq,
            'rev' => (int) $message->rev,
            'created_at' => Present::stamp($message->created_at),
            'album_id' => $message->album_id,
        ];

        $attachment = isset(self::KINDS[$message->type])
            ? MessageSerialiser::attachmentFor((int) $message->id)
            : null;

        if ($attachment !== null) {
            $d['attachment'] = $attachment;
        }

        return ['deduped' => $deduped, 'cid' => (int) $message->conversation_id, 'd' => $d];
    }

    private static function elapsed(int|float $started): float
    {
        return round((hrtime(true) - $started) / 1_000_000, 3);
    }
}
