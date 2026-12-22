package chat.skein.ui

import chat.skein.data.AttachmentState
import chat.skein.data.TransferProgress
import chat.skein.data.attachmentState
import chat.skein.db.MessagePage
import chat.skein.db.PeerWatermarks
import chat.skein.db.ThreadPage

enum class SendState { Sent, Queued, Failed }

enum class Tick { None, Sent, Delivered, Read }

data class Bubble(
    val localId: String,
    /**
     * The server's identifier, null until the acknowledgement lands.
     *
     * It is here because it is the only name a parent can be given on the wire: a reply
     * carries `parent_message_id`, the quote join reads `p.server_id`, and `threadPage` binds
     * `:root` as one. Carrying it on the bubble is what lets Reply and Open-thread act on the
     * row already on screen instead of re-reading it, and its nullness is the same fact
     * [seq]'s is — which is why the long-press menu, hidden on a pending bubble, can never
     * reach a null one.
     */
    val serverId: String?,
    val body: String?,
    val mine: Boolean,
    val seq: Long?,
    val type: String,
    val sendState: SendState,
    val tick: Tick,
    val createdAt: Long,
    val edited: Boolean,
    val deleted: Boolean,
    /**
     * A server-authored conversation event — no sender, so no author to resolve and no side to
     * align to. It renders as a centred inline event row, never as a bubble with an unresolved
     * author. Derived from `sender_id IS NULL`, which is the storage-level definition the
     * server enforces, rather than from `type` alone: the two agree, and the null is what
     * would otherwise crash a renderer that assumed an author.
     */
    val system: Boolean,
    /** Who wrote it, for the name lookup. Null exactly when [system] is true. */
    val senderId: String?,
    val senderName: String?,
    /** The sender's account is deleted. */
    val senderDeleted: Boolean = false,
    /**
     * The author's picture, for the 28dp avatar beside the last bubble of a group run. Null in
     * a DM, for my own messages, and while the profile has not synced.
     */
    val senderAvatarUrl: String? = null,
    /**
     * The author's display name whatever the chat type, for the one place a one-to-one chat
     * names its sender: the quote of a reply.
     */
    val authorName: String? = null,
    /**
     * The rendered event line for a [system] row, names substituted at render time. Non-null
     * exactly when [system] is true, and never raw JSON: an unrecognised kind is the neutral
     * placeholder.
     */
    val systemText: String?,
    /**
     * The local `attachment` row, joined in by `messagePage`. Non-null for a `media` or
     * `voice` message this device holds a row for, and null for everything else.
     *
     * Uploading introduces no sixth message state. [sendState] and [tick] do not consult this
     * field: a media message is [SendState.Queued] until it has a `seq` and [SendState.Sent]
     * after, identically to text, and the permitted states remain pending, sent, delivered,
     * read and failed with the transitions unchanged. Upload progress is a *decoration* on the
     * queued state, merged at render time from an in-memory map — see [transferFraction].
     */
    val attachment: BubbleAttachment? = null,
    /**
     * The quote chip's contents when this message is a reply, joined in live by `messagePage`.
     * Null when it replies to nothing, and null while the parent has not synced — a transient
     * the chip renders as a neutral placeholder.
     */
    val quote: BubbleQuote? = null,
    /** How many non-deleted direct replies this message has. Zero renders nothing. */
    val replyCount: Long = 0,
    /**
     * One entry per distinct emoji on this message, `emoji × count`, outlined when [mine].
     * Grouped, counted and ordered in SQL by `reactionPage`, merged onto the bubble at render
     * time and stored nowhere — no count column, no "mine" flag, no denormalised chip string,
     * because a stored derivation is two mechanisms for one truth.
     *
     * Reacting introduces no new message state. [sendState] and [tick] do not consult this
     * field, exactly as they do not consult [attachment]: the permitted states remain pending,
     * sent, delivered, read and failed, with the transitions unchanged.
     */
    val reactions: List<ReactionChip> = emptyList(),
    /**
     * The link preview's card, joined in by `messagePage`/`threadPage`. Null when this message
     * holds none — which is most messages, and which covers "not yet fetched", "the fetch was
     * refused" and "the page had no metadata" indistinguishably. There is no third state and no
     * loading state: see `LinkPreviewCard` (Screens.kt).
     */
    val preview: BubbleLinkPreview? = null,
    /**
     * This user's own private mark on this message, joined in by `messagePage`/`threadPage`
     * from the local `starred` mirror.
     *
     * Presence is the star, so this is a `Boolean` derived from one nullable column and there
     * is no instant on the bubble: nothing draws one, and carrying it would invite a "starred
     * at" nobody asked for. It labels the menu's one entry — Star or Unstar, two gestures
     * rather than a toggle whose state a user must infer — and draws the small marker beside
     * the tick.
     */
    val starred: Boolean = false,
    /**
     * The poll on a `poll` message, merged in by the ViewModel from the two
     * `pollPage`/`pollVotePage` Flows — deliberately not read from the message row, because a
     * join would multiply that query's cardinality by the option count. That is [reactions]'
     * own arrangement, one sibling along.
     *
     * Null on every other type and on a tombstoned poll.
     */
    val poll: BubblePoll? = null,
    /** The contact card. Joined by the page queries, `attachment`'s 0..1 shape. */
    val contact: BubbleContact? = null,
    /** The static location. The same shape, one sidecar over. */
    val location: BubbleLocation? = null,
    /**
     * The sticker this message shows, joined by the page queries — the card's 0..1 shape.
     * Dimensions ride the sidecar so the bubble occupies its final size before a byte of the
     * image arrives, the media renderer's rule.
     */
    val sticker: BubbleSticker? = null,
    /**
     * When the server will tombstone this message, epoch ms on the server clock, null for a
     * message that does not disappear. It draws the small timer glyph beside the tick and does
     * NOTHING else: no countdown, no local hiding — disappearance is the server's tombstone
     * arriving by rev, one mechanism.
     */
    val expiresAt: Long? = null,
    /** The album the message was sent in, or null. */
    val albumId: String? = null,
)

/**
 * The link-preview card's contents — the URL it points at and whatever of the title,
 * description and image the source page supplied.
 */
data class BubbleLinkPreview(val url: String, val title: String?, val description: String?, val imageUrl: String?) {
    /**
     * Whether there is anything to draw beyond the bare link. A preview row always has a [url]
     * — the sender already sees it in the body — so a card with no title, no description and
     * no image would be a second copy of text that is directly above it.
     */
    val renderable: Boolean get() = !title.isNullOrBlank() || !description.isNullOrBlank() || imageUrl != null
}

data class ReactionChip(val emoji: String, val count: Long, val mine: Boolean)

/**
 * One option of a poll, with its tally.
 *
 * [count] and [mine] are DERIVED by `pollVotePage` and stored nowhere — `ReactionChip`'s rule,
 * and for its reason: a stored derivation is two mechanisms for one truth and needs a rule for
 * what happens when they disagree. The server does not send either, for a further reason of its
 * own: the payload is one serialisation broadcast to every channel, so "did I vote" cannot be a
 * field on it.
 */
data class PollOption(val index: Long, val label: String, val count: Long, val mine: Boolean)

/**
 * A contact card's renderable half. The stored profile copy is the FALLBACK; the ViewModel
 * substitutes the local `user` row when this device holds one, so a rename this device knows
 * about shows on every card immediately — the wire copy exists for a user this device has never
 * synced.
 *
 * [deleted] is read live off the `user` table by the same query, never off the card's own
 * snapshot columns — see `Message.sq`'s `ccu` join for why that is strictly fresher than the
 * wire copy the other two fields fall back to.
 */
data class BubbleContact(val userId: String, val username: String?, val displayName: String?, val deleted: Boolean = false)

/** A static location: the coordinate, the optional place name. */
data class BubbleLocation(val lat: Double, val lng: Double, val label: String?)

/**
 * A sticker reference and the size its bubble occupies.
 *
 * [animated] and [emoji] ride the same sidecar the dimensions do, read off the local row rather
 * than the catalog mirror: a retired pack's sticker still plays and still reads "Sticker: 😀"
 * with no picker lookup, because the facts a message needs to render itself travel with the
 * message.
 */
data class BubbleSticker(val stickerId: String, val width: Long, val height: Long, val animated: Boolean = false, val emoji: String? = null)

/**
 * A poll's whole renderable state. The question is NOT here: it is the message's ordinary
 * [Bubble.body], which is what lets search, the chat-list preview and the edit rules treat a
 * poll as the ordinary message it is.
 *
 * [closed] is a `Boolean` derived from the server's nullable `closed_at`, for
 * [Bubble.starred]'s reason: nothing draws the instant, and carrying it would invite a "closed
 * at" nobody asked for.
 */
data class BubblePoll(val options: List<PollOption>, val multi: Boolean, val closed: Boolean) {
    val totalVotes: Long get() = options.sumOf { it.count }

    /**
     * True once this device's user holds any option — what turns bars from hidden to shown.
     */
    val voted: Boolean get() = options.any { it.mine }
}

data class BubbleQuote(
    val messageId: String,
    val senderId: String?,
    val senderName: String?,
    val body: String?,
    val type: String?,
    val deleted: Boolean,
    /** The parent's attachment kind, so a quoted photo reads as "Photo" rather than blank. */
    val attachmentKind: String?,
    /**
     * The parent attachment's own flags, read the same way [BubbleAttachment]'s are: so a
     * quoted GIF or sticker reads "GIF"/"Sticker" in the chip, matching [mediaKindLabel]'s
     * precedence, rather than the bare [attachmentKind] word.
     */
    val attachmentAnimated: Boolean = false,
    val attachmentBorderless: Boolean = false,
    /** The parent is this device's user's own message: the block reads "You". */
    val mine: Boolean = false,
    /** The parent picture's thumbnail on disk, for the block's 40dp square. */
    val thumbPath: String? = null,
    /** The parent's local id, to fetch a missing thumbnail through `ensureThumbnail`. */
    val parentLocalId: String? = null,
)

/**
 * Everything a media bubble lays out and paints from, and nothing else.
 *
 * Every field here arrives in the sync batch: the aspect box comes from [width]/[height], the
 * fill from [blurhash], the running time from [durationMs], the document row from [mime] and
 * [size]. No original and no thumbnail is fetched to lay out or paint — fetching bytes is a
 * separate, lazy, authenticated act, and [state] is what says whether one is even possible.
 */
data class BubbleAttachment(
    /**
     * NULL until the upload is acknowledged; the download routes need it, so a null one is a
     * row whose bytes are this device's own staged file and nobody else's yet.
     */
    val serverId: String?,
    val kind: String,
    val mime: String,
    val size: Long,
    val width: Long?,
    val height: Long?,
    val durationMs: Long?,
    val blurhash: String?,
    /** Derived, never stored — see [chat.skein.data.attachmentState]. */
    val state: AttachmentState,
    val localPath: String?,
    val thumbPath: String?,
    /**
     * A GIF, or a WebP with the VP8X animation bit. Read off the row rather than sniffed from
     * bytes — [VisualAttachment] plays through Coil when this is true, badges over 3 MB, and
     * never fetches an original automatically under reduced motion.
     */
    val animated: Boolean = false,
    /**
     * The frameless hint: sticker-shaped content of at most 1024 px on the longest edge, sent
     * through the keyboard/clipboard/drag. A `borderless` attachment draws exactly like a
     * catalog sticker — no bubble fill, at most 160 dp, no BlurHash, no Edit.
     */
    val borderless: Boolean = false,
    /**
     * The name the document was sent under, already sanitised and bounded by the server on
     * ingest — this client re-sanitises nothing and must not start.
     *
     * A label and never a location. It addresses no bytes, it decided neither [kind] nor [mime]
     * nor where the original is stored, and it is rendered as text and never as markup, beside
     * the sniffed [mime] so a name that disagrees with the bytes is visible rather than
     * concealed.
     */
    val filename: String? = null,
) {
    /**
     * The aspect ratio to reserve, or `null` when the row carries no dimensions — a document,
     * a voice note, or a visual attachment whose server row has not landed yet.
     *
     * Clamped rather than trusted: a 4000×3 panorama would otherwise reserve a box one pixel
     * tall inside a bubble, and a corrupt zero would divide by zero. The clamp is the same
     * decision `MediaScale.fit` makes for the same reason.
     */
    val aspectRatio: Float?
        get() {
            val w = width ?: return null
            val h = height ?: return null
            if (w <= 0 || h <= 0) return null
            return (w.toFloat() / h.toFloat()).coerceIn(MIN_ASPECT, MAX_ASPECT)
        }

    private companion object {
        const val MIN_ASPECT = 0.5f
        const val MAX_ASPECT = 2.0f
    }
}

/**
 * Send state is derived, never stored. There is no `send_state` column — that would be two
 * mechanisms for one truth.
 */
fun MessagePage.sendState(): SendState = when {
    seq != null -> SendState.Sent

    // the server ordered it; nothing else matters
    outbox_state == "failed" -> SendState.Failed

    else -> SendState.Queued
}

/**
 * Whether the long-press menu — the quick-set reaction bar, Reply, Edit and Delete — may be
 * drawn on this bubble at all.
 *
 * Hidden, not disabled, in both false cases, matching the member-list screen's rule for admin
 * actions: an affordance that cannot work should not be drawn. A bubble with no `seq` is
 * pending, so the wire has no name for it — every action in the menu needs one — and a
 * tombstone holds no reactions, has nothing left to quote and nothing left to edit.
 */
fun Bubble.menuable(): Boolean = seq != null && !deleted

/**
 * The two integers a tick is derived from — whichever side supplied them.
 *
 * A DM's come from the peer's participant row, which is also the only source of "seen 4:12 PM".
 * A group's come from the conversation row's `min_read_seq` / `min_delivered_seq`, the server's
 * MIN over current participants: `peerWatermarks` is `WHERE user_id != :me LIMIT 1`, which is
 * correct for a DM and arbitrary for a group — it would show whichever of five hundred members
 * SQLite happened to return.
 */
data class TickWatermarks(val readSeq: Long, val deliveredSeq: Long)

fun PeerWatermarks.toTickWatermarks() = TickWatermarks(readSeq = last_read_seq, deliveredSeq = last_delivered_seq)

/** Ticks come from the watermarks. */
fun MessagePage.tick(peer: TickWatermarks?, mine: Boolean): Tick {
    val s = seq
    if (!mine || s == null || peer == null) return Tick.None
    return when {
        peer.readSeq >= s -> Tick.Read
        peer.deliveredSeq >= s -> Tick.Delivered
        else -> Tick.Sent
    }
}

/**
 * @param name resolves a user id to a display name from the local `user` table. Returning
 *  null means "not held yet", which is a fetch the caller schedules — never a rendered
 *  "Someone".
 */
fun MessagePage.toBubble(
    peer: TickWatermarks?,
    me: String,
    isGroup: Boolean = false,
    senderDeleted: (String) -> Boolean = { false },
    avatar: (String) -> String? = { null },
    name: (String) -> String? = { null },
): Bubble {
    // `sender_id` is nullable since v2 — a system row has no author. A null is neither mine
    // nor theirs, so it takes no side and no tick.
    val system = sender_id == null
    val mine = !system && sender_id == me
    return Bubble(
        localId = local_id,
        serverId = server_id,
        body = body,
        mine = mine,
        seq = seq,
        type = type,
        sendState = sendState(),
        tick = tick(peer, mine),
        createdAt = created_at ?: local_created_at,
        edited = edited_at != null,
        deleted = deleted_at != null,
        system = system,
        senderId = sender_id,
        senderName = if (isGroup && !mine && sender_id != null) name(sender_id) else null,
        senderDeleted = isGroup && !mine && sender_id != null && senderDeleted(sender_id),
        senderAvatarUrl = if (isGroup && !mine && sender_id != null) avatar(sender_id) else null,
        authorName = if (!mine && sender_id != null) name(sender_id) else null,
        systemText = if (system) systemEventText(body, name) else null,
        attachment = toBubbleAttachment(),
        // `cc_user_id` and `lc_lat` are the witnesses, `att_kind`'s rule: NOT NULL on their
        // tables, so a null here means the LEFT JOIN found no row.
        contact = cc_user_id?.let { BubbleContact(it, cc_username, cc_display_name, cc_deleted == 1L) },
        location = lc_lat?.let { lat -> BubbleLocation(lat, lc_lng ?: 0.0, lc_label) },
        sticker = st_sticker_id?.let { sid -> BubbleSticker(sid, st_width ?: 0L, st_height ?: 0L, st_animated == 1L, st_emoji) },
        expiresAt = expires_at,
        preview = toBubbleLinkPreview(),
        quote = toBubbleQuote(me, name),
        replyCount = reply_count ?: 0,
        // Merged in by the ViewModel from `reactionPage`, the second Flow — deliberately not
        // read from this row, because a GROUP BY join would multiply this query's cardinality.
        reactions = emptyList(),
        // Presence is the star: the `LEFT JOIN starred` projects one nullable column and a
        // null is "not starred", so the whole marker is a null check. No second query and no
        // merge step — unlike reactions, a star is one row per message and the join multiplies
        // nothing.
        starred = starred_at != null,
        albumId = album_id,
    )
}

/**
 * The quoted parent, or null when this message replies to nothing.
 *
 * `parent_id` is the witness rather than any joined column: it is the reply's OWN column, so
 * it is non-null exactly when a quote should be drawn — including in the window where the
 * parent itself has not synced and every `p.*` column is null. Keying on a joined column
 * instead would make the chip disappear during that window, which is precisely when the user
 * needs to be told the parent is on its way.
 */
private fun MessagePage.toBubbleQuote(me: String, name: (String) -> String?): BubbleQuote? {
    val parentId = parent_id ?: return null
    val sender = parent_sender_id
    return BubbleQuote(
        messageId = parentId,
        senderId = sender,
        senderName = if (sender != null && sender != me) name(sender) else null,
        body = parent_body,
        type = parent_type,
        deleted = parent_deleted_at != null,
        attachmentKind = parent_att_kind,
        attachmentAnimated = parent_att_animated == 1L,
        attachmentBorderless = parent_att_borderless == 1L,
        mine = sender != null && sender == me,
        thumbPath = parent_att_thumb_path,
        parentLocalId = parent_local_id,
    )
}

/** The quotation a reply to this bubble would render. */
fun Bubble.asQuote(): BubbleQuote? {
    val parent = serverId ?: return null
    return BubbleQuote(
        messageId = parent,
        senderId = senderId,
        // The same name the reply's quote will carry: resolved for any chat type.
        senderName = authorName,
        body = body,
        type = type,
        deleted = deleted,
        attachmentKind = attachment?.kind,
        attachmentAnimated = attachment?.animated ?: false,
        attachmentBorderless = attachment?.borderless ?: false,
        mine = mine,
        thumbPath = attachment?.thumbPath,
        parentLocalId = localId,
    )
}

/**
 * A thread row as a bubble.
 *
 * `threadPage` is `messagePage` with a different `WHERE` and the opposite sort, so its rows are
 * projected onto [MessagePage] and rendered by the same [toBubble] — one derivation of send
 * state, ticks, system rows, names and attachments, not two. A second copy of those rules is a
 * second place for the thread and the main flow to disagree about a message they are both
 * showing.
 */
fun ThreadPage.toBubble(
    peer: TickWatermarks?,
    me: String,
    isGroup: Boolean = false,
    senderDeleted: (String) -> Boolean = { false },
    avatar: (String) -> String? = { null },
    name: (String) -> String? = { null },
): Bubble = toMessagePage().toBubble(peer, me, isGroup, senderDeleted, avatar, name)

private fun ThreadPage.toMessagePage(): MessagePage = MessagePage(
    local_id = local_id,
    server_id = server_id,
    conversation_id = conversation_id,
    sender_id = sender_id,
    seq = seq,
    rev = rev,
    type = type,
    body = body,
    created_at = created_at,
    local_created_at = local_created_at,
    edited_at = edited_at,
    deleted_at = deleted_at,
    outbox_state = outbox_state,
    outbox_attempts = outbox_attempts,
    att_server_id = att_server_id,
    att_kind = att_kind,
    att_mime = att_mime,
    att_size = att_size,
    att_width = att_width,
    att_height = att_height,
    att_duration_ms = att_duration_ms,
    att_blurhash = att_blurhash,
    att_evicted = att_evicted,
    att_local_path = att_local_path,
    att_thumb_path = att_thumb_path,
    att_filename = att_filename,
    att_animated = att_animated,
    att_borderless = att_borderless,
    // `threadPage` carries the preview join too, so a reply holding a link renders its card on
    // the thread screen and in the main flow from one mapping.
    lp_url = lp_url,
    lp_title = lp_title,
    lp_description = lp_description,
    lp_image_url = lp_image_url,
    // The starred join too, for the same reason: a reply can be starred like any other
    // acknowledged message, so its marker belongs on it wherever it is drawn.
    starred_at = starred_at,
    // The card and location joins, projected on both pages for the filename's reason: one
    // mapping renders both surfaces.
    cc_user_id = cc_user_id,
    cc_username = cc_username,
    cc_display_name = cc_display_name,
    cc_avatar_url = cc_avatar_url,
    // The card's live tombstone flag, projected for the same reason as every other joined
    // column on this page: one mapping renders both surfaces.
    cc_deleted = cc_deleted,
    lc_lat = lc_lat,
    lc_lng = lc_lng,
    lc_label = lc_label,
    // The expiry join, the same rule again: the glyph belongs on the message wherever it is
    // drawn.
    expires_at = expires_at,
    st_sticker_id = st_sticker_id,
    st_width = st_width,
    st_height = st_height,
    st_animated = st_animated,
    st_emoji = st_emoji,
    parent_id = null,
    parent_sender_id = null,
    parent_body = null,
    parent_type = null,
    parent_deleted_at = null,
    parent_att_kind = null,
    parent_att_animated = null,
    parent_att_borderless = null,
    parent_att_thumb_path = null,
    parent_local_id = null,
    // The thread IS the reply list, so a count of it beside the root would be the screen
    // counting what it is already showing.
    reply_count = null,
    album_id = album_id,
)

/**
 * The joined attachment columns as one object, or null when the LEFT JOIN found no row.
 *
 * `att_kind` is the witness: it is `NOT NULL` on the table, so a null here means there is no
 * attachment, and every other column can then be read without a second null check that would
 * only ever be answering the same question.
 */
private fun MessagePage.toBubbleAttachment(): BubbleAttachment? {
    val kind = att_kind ?: return null
    return BubbleAttachment(
        serverId = att_server_id,
        kind = kind,
        mime = att_mime.orEmpty(),
        size = att_size ?: 0,
        width = att_width,
        height = att_height,
        durationMs = att_duration_ms,
        blurhash = att_blurhash,
        state = attachmentState(att_local_path, att_evicted ?: 0L),
        localPath = att_local_path,
        thumbPath = att_thumb_path,
        filename = att_filename,
        animated = att_animated == 1L,
        borderless = att_borderless == 1L,
    )
}

/**
 * The joined preview columns as one object, or null when the LEFT JOIN found no row.
 *
 * `lp_url` is the witness, on [toBubbleAttachment]'s rule and for its reason: it is `NOT NULL`
 * on `link_preview`, so a null here means there is no preview row at all, and the other three
 * columns can then be read without a second null check answering the same question.
 */
private fun MessagePage.toBubbleLinkPreview(): BubbleLinkPreview? {
    val url = lp_url ?: return null
    return BubbleLinkPreview(url = url, title = lp_title, description = lp_description, imageUrl = lp_image_url)
}

/**
 * Transfer progress as a 0..1 fraction, or null when there is none to show.
 *
 * Progress renders on the same row as the message — there is no second bubble. The bubble is
 * already [SendState.Queued] from SQL; this is a decoration merged on top of the state SQL
 * already supplies, read from one in-memory map keyed by `client_id`.
 */
fun Bubble.transferFraction(progress: Map<String, TransferProgress>): Float? {
    if (attachment == null || sendState != SendState.Queued) return null
    val transfer = progress[localId] ?: return null
    val total = transfer.total?.takeIf { it > 0 } ?: return null
    return (transfer.sent.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}
