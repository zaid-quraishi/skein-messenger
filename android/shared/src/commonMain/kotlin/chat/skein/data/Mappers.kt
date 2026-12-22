package chat.skein.data

import chat.skein.db.AttachmentQueries
import chat.skein.db.CardQueries
import chat.skein.db.ExpiryQueries
import chat.skein.db.MentionQueries
import chat.skein.db.PinQueries
import chat.skein.db.PollQueries
import chat.skein.db.ReactionQueries
import chat.skein.db.StickerQueries
import chat.skein.net.WireAttachment
import chat.skein.net.WireContact
import chat.skein.net.WireConversation
import chat.skein.net.WireLocation
import chat.skein.net.WireMessage
import chat.skein.net.WireParticipant
import chat.skein.net.WirePin
import chat.skein.net.WirePoll
import chat.skein.net.WireReaction
import chat.skein.net.WireSticker
import chat.skein.net.WireUser

/** The shape written to the local `message` table. */
data class LocalMessage(
    val localId: String,
    val serverId: String?,
    val conversationId: String,
    /** NULL for a `system` message — the server's own unattributed rows. Never a sentinel. */
    val senderId: String?,
    val parentId: String?,
    val seq: Long?,
    val rev: Long?,
    val type: String,
    val body: String?,
    val createdAt: Long?,
    val editedAt: Long?,
    val deletedAt: Long?,
    /** The album the message was sent in, or null. */
    val albumId: String? = null,
)

data class LocalConversation(
    val id: String,
    val type: String,
    val title: String?,
    val avatarUrl: String?,
    val lastSeq: Long,
    val lastRev: Long,
    val lastMessageAt: Long?,
    val preview: String?,
    val senderId: String?,
    /** Null ⇒ this payload did not carry the group aggregate; keep whatever is stored. */
    val memberCount: Long?,
    val minReadSeq: Long?,
    val minDeliveredSeq: Long?,
    /** The requester's own folder assignment and archive marker. */
    val folderId: String?,
    val archivedAt: Long?,
    val pinned: Long,
    val mutedUntil: Long?,
    /**
     * The disappearing timer: a conversation fact the server owns, seconds, null is off —
     * [folderId]'s verbatim-write contract, not the aggregate's keep-what-was-stored one,
     * because the key is always present on a current server's wire and clearing the timer must
     * clear the mirror.
     */
    val disappearSeconds: Long?,
    /**
     * The two group permission flags: conversation facts the server owns, nullable here because
     * the wire is additive-defaulted — the upsert's COALESCE keeps the stored value when an
     * older payload says nothing.
     */
    val membersCanSend: Long?,
    val membersCanEditInfo: Long?,
    /**
     * The message-request pair: [request] is "this arrived from somebody I have no tie to and I
     * have not answered", [pending] is "the person I wrote to has not answered yet".
     */
    val request: Long,
    val pending: Long,

    /**
     * The cross-device draft and the stamp it was written at.
     *
     * Neither is written by `upsertConversation`, and neither ever will be, which is the
     * property `Conversation.sq` states for `draft` and `wallpaper`: a column the delta's
     * upsert names is a column the delta can clear. They are here for the same reason [pinned]
     * and [mutedUntil] are — carried on this record so the conversion from ISO to epoch-millis
     * happens in this file, where every other timestamp's does, and then applied by
     * `applyDelta` through a rule of their own ([DraftSync.decide]) rather than verbatim.
     */
    val draft: String?,
    val draftUpdatedAt: Long?,
)

data class LocalParticipant(
    val conversationId: String,
    val userId: String,
    val role: String,
    val joinedAt: Long,
    val lastReadSeq: Long,
    val lastReadAt: Long?,
    val lastDeliveredSeq: Long,
    val lastDeliveredAt: Long?,
)

data class LocalUser(
    val id: String,
    val username: String,
    val displayName: String,
    val avatarUrl: String?,
    /** Schema v8. Null is the ordinary state — every surface renders a user without one. */
    val about: String?,
    /**
     * Schema v19. The tombstone: false for every account this device has ever held until the
     * server serves it deleted.
     */
    val deleted: Boolean,
)

/**
 * `localId = clientId ?: serverId` — server-minted `system` rows carry no `client_id`. This is
 * what makes the pending row and the acked row literally the same row: the primary key never
 * changes when a send is acknowledged.
 *
 * [fallbackCid] is the conversation id from the CONTAINER — a sync batch's `cid`, or a socket
 * envelope's `cid`. The server sends it once per container rather than repeating it on every
 * message, so this is the normal source, not an error path.
 */
fun WireMessage.toLocal(fallbackCid: String): LocalMessage = LocalMessage(
    localId = clientId ?: id,
    serverId = id,
    conversationId = conversationId ?: fallbackCid,
    senderId = senderId,
    parentId = parentMessageId,
    seq = seq,
    rev = rev,
    type = type,
    body = body,
    createdAt = Timestamps.parseMillis(createdAt),
    editedAt = Timestamps.parseMillis(editedAt),
    deletedAt = Timestamps.parseMillis(deletedAt),
    albumId = albumId,
)

/**
 * The one place a [WireAttachment] becomes a local row. All three inbound paths — the sync
 * batch's transaction, the socket applier's, and `applyAck`'s — go through it, inside the same
 * transaction as the message that carried it, so a message and its attachment commit together
 * or not at all.
 *
 * [localId] is the owning message's local id, which is the attachment's primary key — see
 * `Attachment.sq`. There is no `LocalAttachment` data class in the shape [LocalMessage] has:
 * the wire object is already flat scalars, so an intermediate would be a second name for the
 * same ten fields with a mapping to keep in step.
 */
fun AttachmentQueries.upsertFromServer(wire: WireAttachment, localId: String) = upsertFromServer(
    localId = localId,
    serverId = wire.id,
    kind = wire.kind,
    mime = wire.mime,
    size = wire.size,
    width = wire.width,
    height = wire.height,
    durationMs = wire.durationMs,
    blurhash = wire.blurhash,
    filename = wire.filename,
    evicted = if (wire.evicted) 1L else 0L,
    animated = if (wire.animated) 1L else 0L,
    borderless = if (wire.borderless) 1L else 0L,
)

/**
 * The wholesale reaction replace: `deleteAllIfCurrent` then one `insertIfCurrent` per wire
 * entry, rev-gated as a pair and used only as a pair.
 *
 * The wire list is authoritative and complete, so replace — not merge — is the whole rule, and
 * an empty [reactions] is a legitimate, meaningful value: it is what a cleared reaction looks
 * like, and what every tombstone carries. `null` and `[]` reach here identically (see
 * [chat.skein.net.WireMessage.reactions]).
 */
fun ReactionQueries.replaceAll(localId: String, reactions: List<WireReaction>, rev: Long?) {
    deleteAllIfCurrent(localId, rev)
    reactions.forEach { insertIfCurrent(localId, it.userId, it.emoji, rev) }
}

/**
 * The wholesale mention replace — [replaceAll]'s pair with the value column removed, rev-gated
 * identically and used only as a pair. Absent and `[]` reach here the same (`orEmpty()` at the
 * call site), and both mean "replace with nothing", which is what empties a tombstone and
 * applies an edit's re-resolution with no special case for either.
 */
fun MentionQueries.replaceAll(localId: String, mentions: List<String>, rev: Long?) {
    deleteAllIfCurrent(localId, rev)
    mentions.forEach { insertIfCurrent(localId, it, rev) }
}

/**
 * The pin replace: one row or none, rev-gated like every sibling. A null [pin] deletes —
 * authoritative absence, which is the whole of "an unpin converges on the sync path" and of a
 * tombstone dropping its bar.
 */
fun PinQueries.replaceAll(localId: String, cid: String, pin: WirePin?, rev: Long?) {
    if (pin == null) {
        deleteIfCurrent(localId, rev)
    } else {
        upsertIfCurrent(localId, cid, pin.by, Timestamps.parseMillis(pin.at), rev)
    }
}

/** The contact-card replace — the pin's one-row shape, one sidecar over. */
fun CardQueries.replaceContact(localId: String, contact: WireContact?, rev: Long?) {
    if (contact == null) {
        deleteContactIfCurrent(localId, rev)
    } else {
        upsertContactIfCurrent(localId, contact.userId, contact.username, contact.displayName, contact.avatarUrl, rev)
    }
}

/** The location replace — the same shape again. */
fun CardQueries.replaceLocation(localId: String, location: WireLocation?, rev: Long?) {
    if (location == null) {
        deleteLocationIfCurrent(localId, rev)
    } else {
        upsertLocationIfCurrent(localId, location.lat, location.lng, location.label, rev)
    }
}

/** The sticker-reference replace — the card's shape, one sidecar over. */
fun StickerQueries.replaceSticker(localId: String, sticker: WireSticker?, rev: Long?) {
    if (sticker == null) {
        deleteRefIfCurrent(localId, rev)
    } else {
        upsertRefIfCurrent(
            localId,
            sticker.id,
            sticker.width,
            sticker.height,
            sticker.emoji,
            if (sticker.animated) 1L else 0L,
            rev,
        )
    }
}

/**
 * The expiry replace — the same shape a third time. An unparseable stamp is treated as absent
 * rather than as zero: a glyph is not worth inventing a time for.
 */
fun ExpiryQueries.replaceExpiry(localId: String, expiresAt: String?, rev: Long?) {
    val millis = expiresAt?.let(Timestamps::parseMillis)
    if (millis == null) {
        deleteIfCurrent(localId, rev)
    } else {
        upsertIfCurrent(localId, millis, rev)
    }
}

/**
 * The wholesale poll replace, and it is [replaceAll]'s shape for [replaceAll]'s reasons: two
 * deletes then one insert per wire entry, rev-gated as a set and used only as a set.
 *
 * The wire object is authoritative and complete, so replace — not merge — is the whole rule. A
 * `null` [poll] is a legitimate, meaningful value: it is what every non-poll message carries
 * and what a tombstoned poll carries, and it clears both tables with no tombstone-specific
 * branch anywhere on this path.
 */
fun PollQueries.replaceAll(localId: String, poll: WirePoll?, rev: Long?) {
    deleteOptionsIfCurrent(localId, rev)
    deleteVotesIfCurrent(localId, rev)

    if (poll == null) return

    val multi = if (poll.multi) 1L else 0L
    val closed = if (poll.closedAt != null) 1L else 0L

    poll.options.forEachIndexed { index, option ->
        insertOptionIfCurrent(localId, index.toLong(), option.label, multi, closed, rev)
        option.voters.forEach { insertVoteIfCurrent(localId, it, index.toLong(), rev) }
    }
}

fun WireConversation.toLocal(): LocalConversation = LocalConversation(
    id = id,
    type = type,
    title = title,
    avatarUrl = avatarUrl,
    lastSeq = lastSeq,
    lastRev = lastRev,
    lastMessageAt = Timestamps.parseMillis(lastMessageAt),
    preview = lastMessagePreview,
    senderId = lastMessageSenderId,
    memberCount = memberCount,
    minReadSeq = minReadSeq,
    minDeliveredSeq = minDeliveredSeq,
    folderId = folderId,
    archivedAt = Timestamps.parseMillis(archivedAt),
    pinned = if (pinned) 1L else 0L,
    mutedUntil = Timestamps.parseMillis(mutedUntil),
    disappearSeconds = disappearSeconds,
    membersCanSend = membersCanSend?.let { if (it) 1L else 0L },
    membersCanEditInfo = membersCanEditInfo?.let { if (it) 1L else 0L },
    request = if (request) 1L else 0L,
    pending = if (pending) 1L else 0L,
    draft = draft,
    // Epoch ms on a CLIENT clock — whichever handset last wrote the draft — and the only stamp
    // on this record that is not the server's. It is compared against the local column and
    // against nothing else (`DraftSync.decide`), which is what leaves a device with a wrong
    // clock able to lose a race but unable to corrupt anything.
    draftUpdatedAt = Timestamps.parseMillis(draftUpdatedAt),
)

fun WireParticipant.toLocal(conversationId: String, now: Long): LocalParticipant = LocalParticipant(
    conversationId = conversationId,
    userId = userId,
    role = role,
    joinedAt = Timestamps.parseMillisOr(joinedAt, now),
    lastReadSeq = lastReadSeq,
    lastReadAt = Timestamps.parseMillis(lastReadAt),
    lastDeliveredSeq = lastDeliveredSeq,
    lastDeliveredAt = Timestamps.parseMillis(lastDeliveredAt),
)

fun WireUser.toLocal(): LocalUser = LocalUser(
    id = id,
    username = username.orEmpty(),
    displayName = displayName ?: username.orEmpty(),
    avatarUrl = avatarUrl,
    // No `orEmpty()` here, unlike `username`: an empty about text and an absent one are the
    // same state and the column stores the absence, so a "" would be a second way to say null.
    about = about,
    deleted = deleted,
)
