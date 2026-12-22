<?php

declare(strict_types=1);

namespace App\Support;

use Illuminate\Support\Facades\DB;

/**
 * The one shape of a message on the wire.
 *
 * `FanOutMessage::handle()` and `FetchMessageDelta::batch()` each hand-built an identical
 * 11-key array from an identical 12-column SELECT, and nothing kept them in agreement. There
 * was no `MessageSerialiser` -- there is a `ConversationSerialiser`, and a `Present` for users
 * and timestamps; messages had neither -- so adding one wire key meant editing two arrays and
 * two column lists that nobody greps for together.
 */
final class MessageSerialiser
{
    /** The `messages` columns every wire path selects, in one place. */
    public const string COLUMNS = 'id, conversation_id, sender_id, sender_device_id, client_id, '
        .'seq, rev, type, body, created_at, edited_at, deleted_at, parent_message_id, album_id';

    /**
     * The message types that can hold an attachment. A `text` or `system` row never carries
     * the key, and never needs the join.
     *
     * @var list<string>
     */
    private const ATTACHABLE = ['media', 'voice'];

    /**
     * @param  list<object>  $rows
     * @return list<array<string, mixed>>
     */
    public static function rows(array $rows): array
    {
        $attachments = self::attachmentsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryAttachment(...)),
        ));

        $reactions = self::reactionsForMessages(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryReactions(...)),
        ));

        $previews = self::previewsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryPreview(...)),
        ));

        $polls = self::pollsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryPoll(...)),
        ));

        $mentions = self::mentionsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryMentions(...)),
        ));

        $pins = self::pinsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, self::mayCarryPin(...)),
        ));

        $contacts = self::contactsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, fn (object $row) => $row->type === 'contact' && $row->deleted_at === null),
        ));

        $locations = self::locationsFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, fn (object $row) => $row->type === 'location' && $row->deleted_at === null),
        ));

        $expiries = self::expiriesFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, fn (object $row) => $row->deleted_at === null),
        ));

        $stickers = self::stickersFor(array_map(
            fn (object $row) => (int) $row->id,
            array_filter($rows, fn (object $row) => $row->type === 'sticker' && $row->deleted_at === null),
        ));

        return array_values(array_map(
            fn (object $row) => self::compose(
                $row,
                $attachments[(int) $row->id] ?? null,
                $reactions[(int) $row->id] ?? [],
                $previews[(int) $row->id] ?? null,
                $polls[(int) $row->id] ?? null,
                $mentions[(int) $row->id] ?? [],
                $pins[(int) $row->id] ?? null,
                $contacts[(int) $row->id] ?? null,
                $locations[(int) $row->id] ?? null,
                $expiries[(int) $row->id] ?? null,
                $stickers[(int) $row->id] ?? null,
            ),
            $rows,
        ));
    }

    /** @return array<string, mixed> */
    public static function one(object $row): array
    {
        $attachments = self::mayCarryAttachment($row)
            ? self::attachmentsFor([(int) $row->id])
            : [];

        $reactions = self::mayCarryReactions($row)
            ? self::reactionsFor((int) $row->id)
            : [];

        $previews = self::mayCarryPreview($row)
            ? self::previewsFor([(int) $row->id])
            : [];

        $polls = self::mayCarryPoll($row)
            ? self::pollsFor([(int) $row->id])
            : [];

        $mentions = self::mayCarryMentions($row)
            ? self::mentionsFor([(int) $row->id])
            : [];

        $pins = self::mayCarryPin($row)
            ? self::pinsFor([(int) $row->id])
            : [];

        $contacts = $row->type === 'contact' && $row->deleted_at === null
            ? self::contactsFor([(int) $row->id])
            : [];

        $locations = $row->type === 'location' && $row->deleted_at === null
            ? self::locationsFor([(int) $row->id])
            : [];

        $expiries = $row->deleted_at === null
            ? self::expiriesFor([(int) $row->id])
            : [];

        $stickers = $row->type === 'sticker' && $row->deleted_at === null
            ? self::stickersFor([(int) $row->id])
            : [];

        return self::compose(
            $row,
            $attachments[(int) $row->id] ?? null,
            $reactions,
            $previews[(int) $row->id] ?? null,
            $polls[(int) $row->id] ?? null,
            $mentions[(int) $row->id] ?? [],
            $pins[(int) $row->id] ?? null,
            $contacts[(int) $row->id] ?? null,
            $locations[(int) $row->id] ?? null,
            $expiries[(int) $row->id] ?? null,
            $stickers[(int) $row->id] ?? null,
        );
    }

    /**
     * The attachment object alone, for the send acknowledgement.
     *
     * @return array<string, mixed>|null
     */
    public static function attachmentFor(int $messageId): ?array
    {
        $attachment = self::attachmentsFor([$messageId])[$messageId] ?? null;

        return $attachment === null ? null : self::attachment($attachment);
    }

    /**
     * The thirteen keys, in this order, with `Present::stamp()` on every timestamp and an
     * explicit int cast on every counter -- pgsql returns bigint columns as strings, and a
     * client that models `seq` as a number would silently receive `"54"`.
     *
     * @param  list<array{user_id: string, emoji: string}>  $reactions
     * @return array<string, mixed>
     */
    private static function compose(
        object $row,
        ?object $attachment,
        array $reactions,
        ?object $preview = null,
        ?array $poll = null,
        array $mentions = [],
        ?array $pinned = null,
        ?array $contact = null,
        ?array $location = null,
        ?string $expiresAt = null,
        ?array $sticker = null,
    ): array {
        $message = [
            'id' => (int) $row->id,
            'client_id' => $row->client_id,
            'sender_id' => $row->sender_id === null ? null : (int) $row->sender_id,
            'sender_device_id' => $row->sender_device_id === null ? null : (int) $row->sender_device_id,
            'seq' => (int) $row->seq,
            'rev' => (int) $row->rev,
            'type' => $row->type,
            'body' => $row->body,
            'created_at' => Present::stamp($row->created_at),
            'edited_at' => Present::stamp($row->edited_at),
            'deleted_at' => Present::stamp($row->deleted_at),
            // An int, like `id` and `sender_id` beside it, and NOT the string the reactions
            // list uses for `user_id`: this is a message identifier and it matches how every
            // other message identifier on this row is cast. `isLenient` parses either into the
            // client's `String?`, so the choice is settled by the row's own register.
            'parent_message_id' => $row->parent_message_id === null ? null : (int) $row->parent_message_id,
            'album_id' => $row->album_id,
        ];

        if ($attachment !== null) {
            $message['attachment'] = self::attachment($attachment);
        }

        if ($reactions !== []) {
            $message['reactions'] = $reactions;
        }

        if ($preview !== null) {
            $message['link_preview'] = self::preview($preview);
        }

        if ($poll !== null) {
            $message['poll'] = $poll;
        }

        if ($mentions !== []) {
            $message['mentions'] = $mentions;
        }

        if ($pinned !== null) {
            $message['pinned'] = $pinned;
        }

        if ($contact !== null) {
            $message['contact'] = $contact;
        }

        if ($location !== null) {
            $message['location'] = $location;
        }

        /*
         * The expiry stamp, absent-when-none and IMMUTABLE: it exists on the wire solely so a
         * bubble can draw the timer glyph. Convergence never reads it -- the tombstone is the
         * one mechanism of disappearance, and it arrives by `rev` like any other delete.
         */
        if ($expiresAt !== null) {
            $message['expires_at'] = $expiresAt;
        }

        if ($sticker !== null) {
            $message['sticker'] = $sticker;
        }

        return $message;
    }

    /**
     * The four keys of the link-preview object, in this order.
     *
     * `title`, `description` and `image` are each NULL when the source page supplied nothing
     * for it -- unlike the object itself, which is absent rather than null -- so a page
     * offering only a title still yields a renderable card and the client branches on three
     * nullable fields instead of on a shape.
     *
     * @return array<string, mixed>
     */
    private static function preview(object $preview): array
    {
        return [
            'url' => $preview->url,
            'title' => $preview->title,
            'description' => $preview->description,
            'image' => $preview->image_key === null ? null : LinkImage::url($preview->image_key),
        ];
    }

    /**
     * The ten keys of the attachment object, in this order, in one place.
     *
     * @return array<string, mixed>
     */
    public static function attachment(object $attachment): array
    {
        return [
            'id' => (int) $attachment->id,
            'kind' => $attachment->kind,
            'mime' => $attachment->mime,
            'size' => (int) $attachment->size,
            // Null rather than omitted or zero-filled for a kind that has none: a voice note
            // and a document carry no dimensions, an image carries no duration, and the
            // client's renderer branches on null.
            'width' => $attachment->width === null ? null : (int) $attachment->width,
            'height' => $attachment->height === null ? null : (int) $attachment->height,
            'duration_ms' => $attachment->duration_ms === null ? null : (int) $attachment->duration_ms,
            'blurhash' => $attachment->blurhash,
            /*
             * The one `??` on this row, and it is a decision rather than a defensive habit --
             * everything else here reads a property the caller is required to have selected,
             * precisely so that failing to select one is a warning rather than a silent null on
             * the wire.
             */
            'filename' => $attachment->filename ?? null,
            'animated' => (bool) $attachment->animated,
            'borderless' => (bool) $attachment->borderless,
            'evicted' => $attachment->evicted_at !== null,
        ];
    }

    /**
     * The reactions on one message, for the single-id path.
     *
     * @return list<array{user_id: string, emoji: string}>
     */
    public static function reactionsFor(int $messageId): array
    {
        return self::reactionsForMessages([$messageId])[$messageId] ?? [];
    }

    /**
     * A tombstone carries no attachment whatever its type -- messaging and sync both require
     * it -- so a deleted row is excluded here rather than filtered later, which also keeps it
     * out of the query's id list.
     */
    private static function mayCarryAttachment(object $row): bool
    {
        return in_array($row->type, self::ATTACHABLE, true) && $row->deleted_at === null;
    }

    /**
     * Tombstones are excluded and NOTHING ELSE is.
     *
     * A tombstone's reactions are destroyed inside the delete transaction, so the query would
     * return nothing for one anyway -- excluding it makes the rule explicit, mirrors
     * `mayCarryAttachment`'s tombstone clause, and keeps the id array narrow.
     */
    private static function mayCarryReactions(object $row): bool
    {
        return $row->deleted_at === null;
    }

    /**
     * Only a `poll` row can carry one, and only while it is not a tombstone --
     * `mayCarryAttachment`'s type test and `mayCarryReactions`' delete test, both, because a
     * poll is the first sibling to which each rule separately applies. A deleted poll is a
     * tombstone like any other: the row survives, its question is gone, and its options and
     * tallies go with it.
     */
    private static function mayCarryPoll(object $row): bool
    {
        return $row->type === 'poll' && $row->deleted_at === null;
    }

    /**
     * Only a live `text` row — the send path's own rule mirrored, so the wire cannot carry a
     * mention the resolver could not have written. A tombstone's mentions vanish with its
     * body, exactly as its reactions do.
     */
    private static function mayCarryMentions(object $row): bool
    {
        return $row->type === 'text' && $row->deleted_at === null;
    }

    /**
     * Any live row may be pinned; the delete transaction removed a tombstone's pin already.
     */
    private static function mayCarryPin(object $row): bool
    {
        return $row->deleted_at === null;
    }

    /**
     * A tombstone carries no preview, and NOTHING ELSE is excluded.
     *
     * `mayCarryReactions`' rule for its reason, one level over: the delete path removes the row
     * inside its own transaction, so the query would return nothing for a tombstone anyway --
     * excluding it here makes the rule explicit, mirrors the tombstone clause the other two
     * carry, and keeps the id array narrow.
     */
    private static function mayCarryPreview(object $row): bool
    {
        return $row->deleted_at === null;
    }

    /**
     * One query for the whole batch, keyed by message id.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, list<array{user_id: string, emoji: string}>> keyed by message id
     */
    private static function reactionsForMessages(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT message_id, user_id, emoji
              FROM reactions
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
             ORDER BY message_id, created_at, user_id
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            // A STRING, deliberately, and the one id on this wire that is not an int:
            // `WireReaction.userId` is a `String`, the chip compares it against the device's
            // own identity as a string, and it never participates in arithmetic. pgsql already
            // hands bigint back as a string, so this cast is a promise rather than a
            // conversion.
            $byMessage[(int) $row->message_id][] = [
                'user_id' => (string) $row->user_id,
                'emoji' => $row->emoji,
            ];
        }

        return $byMessage;
    }

    /**
     * One query for the whole batch, keyed by message id.
     *
     * `attachmentsFor`'s shape and `attachmentsFor`'s reason: a `/sync` batch is up to 200
     * messages and runs on cold start, on socket subscribe, on every foreground and on every
     * push wake, so one query per row would be 200 round trips on the hottest path in the
     * product.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, object> keyed by message id
     */
    private static function previewsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        // `created_at` is deliberately not selected: it is not on the wire, and a column that
        // is never fetched cannot be leaked by a future edit to `preview()`.
        $rows = DB::select(<<<'SQL'
            SELECT message_id, url, title, description, image_key
              FROM link_previews
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id] = $row;
        }

        return $byMessage;
    }

    /**
     * The poll object alone, for the vote and close acknowledgements.
     *
     * Public for `attachmentFor`'s reason, which is the load-bearing one: the ack is not a
     * message row, but the poll object inside it must be the same shape the wire carries,
     * because a client has one renderer. Reaching that shape through this class rather than
     * rebuilding it in two actions is what makes "one shape" structural instead of a promise
     * three files make separately.
     *
     * @return array<string, mixed>|null
     */
    public static function pollFor(int $messageId): ?array
    {
        return self::pollsFor([$messageId])[$messageId] ?? null;
    }

    /**
     * The poll sibling: the options as sent, the voters per option, the multi-select flag, and
     * whether it is closed.
     *
     * `polls` and `poll_votes` are read with one batched `= ANY(:ids)` each, the shape every
     * sibling loader here uses. Joining them instead would multiply a poll's row by its vote
     * count and make the options arrive once per voter, which is the same cardinality trap
     * `reactionPage` avoids on the client.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, array<string, mixed>> keyed by message id
     */
    private static function pollsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $ids = '{'.implode(',', $messageIds).'}';

        $polls = DB::select(<<<'SQL'
            SELECT message_id, options, multi, closed_at
              FROM polls
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => $ids]);

        if ($polls === []) {
            return [];
        }

        $votes = DB::select(<<<'SQL'
            SELECT message_id, option_idx, user_id
              FROM poll_votes
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
             ORDER BY message_id, option_idx, created_at, user_id
        SQL, ['ids' => $ids]);

        $votersByMessage = [];

        foreach ($votes as $vote) {
            $votersByMessage[(int) $vote->message_id][(int) $vote->option_idx][] = (string) $vote->user_id;
        }

        $byMessage = [];

        foreach ($polls as $poll) {
            $id = (int) $poll->message_id;
            $labels = json_decode((string) $poll->options, true, 512, JSON_THROW_ON_ERROR);

            $options = [];

            foreach ($labels as $index => $label) {
                $options[] = [
                    'label' => $label,
                    'voters' => $votersByMessage[$id][$index] ?? [],
                ];
            }

            $byMessage[$id] = [
                'options' => $options,
                'multi' => (bool) $poll->multi,
                'closed_at' => Present::stamp($poll->closed_at),
            ];
        }

        return $byMessage;
    }

    /**
     * The pin object alone, for the `pin.update` frame. Public for `pollFor`'s reason: the
     * frame and the message row must carry ONE shape.
     *
     * @return array{by: string, at: string|null}|null
     */
    public static function pinFor(int $messageId): ?array
    {
        return self::pinsFor([$messageId])[$messageId] ?? null;
    }

    /**
     * The `pinned` sibling: who pinned it and when. Present only while pinned — most rows are
     * not, and the absent key costs nothing on every one of them.
     *
     * `by` is a STRING id (the reactions register: compared against a device's own identity,
     * never arithmetic); `at` is stamped for the pin bar's newest-first ordering.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, array{by: string, at: string|null}> keyed by message id
     */
    private static function pinsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT message_id, pinned_by, pinned_at
              FROM message_pins
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id] = [
                'by' => (string) $row->pinned_by,
                'at' => Present::stamp($row->pinned_at),
            ];
        }

        return $byMessage;
    }

    /**
     * The expiry stamps: message_id -> Iso8601 expires_at. Loaded for every live row rather
     * than per type -- any type can expire -- and emitted as a bare scalar rather than an
     * object, because there is exactly one fact and it never changes.
     *
     * @param  list<int>  $messageIds
     * @return array<int, string>
     */
    private static function expiriesFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT message_id, expires_at
              FROM message_expiries
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id] = (string) Present::stamp($row->expires_at);
        }

        return $byMessage;
    }

    /**
     * The sticker sibling: the REFERENCE resolved to what a renderer needs before a byte
     * arrives -- id, pack, the dimensions the bubble occupies (the media renderer's
     * sized-before-fetched rule), and now `animated` and `emoji`. Never the bytes and never a
     * URL: the route is the client's to build, and the file is immutable catalog served to any
     * authenticated user.
     *
     * @param  list<int>  $messageIds
     * @return array<int, array{id: string, pack_id: string, width: int, height: int, animated: bool, emoji: ?string}>
     */
    private static function stickersFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT ms.message_id, s.id, s.pack_id, s.width, s.height, s.animated, s.emoji
              FROM message_stickers ms
              JOIN stickers s ON s.id = ms.sticker_id
             WHERE ms.message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id] = [
                'id' => (string) $row->id,
                'pack_id' => (string) $row->pack_id,
                'width' => (int) $row->width,
                'height' => (int) $row->height,
                'animated' => (bool) $row->animated,
                'emoji' => $row->emoji,
            ];
        }

        return $byMessage;
    }

    /**
     * The contact sibling, resolved to the CURRENT profile at read time — that is the feature:
     * identity is username-based, so a card is a live reference and never a frozen copy that
     * renames leave stale.
     *
     * A LEFT-join shape is not needed: `message_contacts.user_id` is RESTRICT'd to `users`, so
     * the join always lands.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, array<string, mixed>> keyed by message id
     */
    private static function contactsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT mc.message_id, u.id, u.username, u.display_name, u.avatar_url, u.deleted_at
              FROM message_contacts mc
              JOIN users u ON u.id = mc.user_id
             WHERE mc.message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $identity = Present::identity($row);

            $byMessage[(int) $row->message_id] = [
                'user_id' => (string) $row->id,
                'username' => $identity['username'],
                'display_name' => $identity['display_name'],
                'avatar_url' => $identity['avatar_url'],
                ...(isset($identity['deleted']) ? ['deleted' => true] : []),
            ];
        }

        return $byMessage;
    }

    /**
     * The location sibling. Coordinates as FLOATS on the wire — pgsql hands numeric back as a
     * string, and a client that models a latitude as a number would silently receive
     * `"19.076000"`.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, array<string, mixed>> keyed by message id
     */
    private static function locationsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT message_id, lat, lng, label
              FROM message_locations
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id] = [
                'lat' => (float) $row->lat,
                'lng' => (float) $row->lng,
                'label' => $row->label,
            ];
        }

        return $byMessage;
    }

    /**
     * The mention list: user ids as STRINGS, matching the reactions list's register — this id
     * is compared against a device's own identity and never does arithmetic.
     *
     * Recipient-independent, like every sibling: one serialisation, every channel, and "was I
     * mentioned" is derived client-side by membership. The ORDER BY is the byte-identity
     * guarantee — two serialisations of an unchanged message must be identical.
     *
     * @param  array<int, int>  $messageIds
     * @return array<int, list<string>> keyed by message id
     */
    private static function mentionsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        $rows = DB::select(<<<'SQL'
            SELECT message_id, user_id
              FROM message_mentions
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
             ORDER BY message_id, user_id
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        foreach ($rows as $row) {
            $byMessage[(int) $row->message_id][] = (string) $row->user_id;
        }

        return $byMessage;
    }

    /**
     * @param  array<int, int>  $messageIds
     * @return array<int, object> keyed by message id
     */
    private static function attachmentsFor(array $messageIds): array
    {
        if ($messageIds === []) {
            return [];
        }

        /*
         * `storage_key` and `thumb_key` are deliberately NOT selected. Nothing downstream may
         * emit them, and a column that is never fetched cannot be leaked by a future edit to
         * `compose()`. `evicted_at` is fetched only to be collapsed into a boolean.
         *
         * `filename` is one more COLUMN ON an EXISTING PROJECTION and not a join: this file
         * contains zero `LEFT JOIN`s -- the three sibling loaders are batched `= ANY(...)`
         * reads, one per BATCH -- so the cost of the tenth wire key is a wider row on a query
         * that already runs, on the hottest path in the product.
         */
        $attachments = DB::select(<<<'SQL'
            SELECT message_id, id, kind, mime, size, width, height, duration_ms, blurhash,
                   filename, animated, borderless, evicted_at
              FROM attachments
             WHERE message_id = ANY(CAST(:ids AS bigint[]))
        SQL, ['ids' => '{'.implode(',', $messageIds).'}']);

        $byMessage = [];

        /*
         * The schema is 1:N-capable while the API binds one. If a second row ever appears for
         * one message, the lowest id wins here rather than whatever the planner returned last
         * -- a deterministic wrong answer being far easier to notice than an unstable one.
         */
        foreach ($attachments as $attachment) {
            $key = (int) $attachment->message_id;
            $existing = $byMessage[$key] ?? null;

            if ($existing === null || (int) $attachment->id < (int) $existing->id) {
                $byMessage[$key] = $attachment;
            }
        }

        return $byMessage;
    }
}
