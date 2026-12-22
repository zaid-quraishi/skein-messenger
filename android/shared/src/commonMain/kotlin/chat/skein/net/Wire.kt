package chat.skein.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * One user record. `about` is a field of it and not a record of its own: it rides every path
 * that already carries a user — the conversation delta's `users` rider, the roster, the batched
 * `GET /users?ids=`, and `PATCH /me/profile`'s own answer — so an about text needs no cursor,
 * no endpoint, no socket frame and no delta. Propagation is eventual and is not real-time,
 * which is the avatar's property inherited rather than re-argued.
 */
@Serializable
data class WireUser(
    @SerialName("id") val id: String,
    @SerialName("username") val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("about") val about: String? = null,
    /**
     * The tombstone marker: absent on a live account, `true` on a deleted one — never
     * present-and-false, so a live account's payload stays byte for byte what it always was.
     * Defaulted rather than nullable because absence and `false` mean the same thing here and a
     * `Boolean` says so directly; `ignoreUnknownKeys` (`Json.kt`) already let a build that
     * predates this field decode the same JSON with the key simply dropped, which is what makes
     * the tombstone parse on every existing build.
     */
    @SerialName("deleted") val deleted: Boolean = false,
)

/**
 * One embedded `participants[]` entry: identity, role and the watermarks — and NOTHING of the
 * requester's own settings.
 */
@Serializable
data class WireParticipant(
    @SerialName("user_id") val userId: String,
    @SerialName("role") val role: String = "member",
    @SerialName("joined_at") val joinedAt: String? = null,
    @SerialName("last_read_seq") val lastReadSeq: Long = 0,
    @SerialName("last_read_at") val lastReadAt: String? = null,
    @SerialName("last_delivered_seq") val lastDeliveredSeq: Long = 0,
    @SerialName("last_delivered_at") val lastDeliveredAt: String? = null,
)

/**
 * One row of the conversation delta's always-present `folders` array — `{id, name, position}`
 * and nothing else, which is the whole shape the server emits.
 *
 * [id] is a `String` like every other id on this wire even though the server emits it as a bare
 * JSON number; `SkeinJson`'s `isLenient` (Json.kt) is what parses `3` into `"3"`, and
 * `Folder.sq`'s `id TEXT` is the same rule on the storage side — one identifier type on this
 * client, no per-table exception.
 */
@Serializable
data class WireFolder(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("position") val position: Long = 0,
)

@Serializable
data class WireConversation(
    @SerialName("id") val id: String,
    @SerialName("type") val type: String = "dm",
    @SerialName("title") val title: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("last_seq") val lastSeq: Long = 0,
    @SerialName("last_rev") val lastRev: Long = 0,
    @SerialName("last_message_at") val lastMessageAt: String? = null,
    @SerialName("last_message_preview") val lastMessagePreview: String? = null,
    @SerialName("last_message_sender_id") val lastMessageSenderId: String? = null,
    // `unread_count` stays on the wire for older clients and is deliberately NOT modelled
    // here: unread is `last_seq` minus myRead, computed when it is read, and a field nothing
    // reads is an invitation to read it.
    /*
     * The requester's own pin and mute, top-level because they are read from the same `JOIN
     * participants p … p.user_id = :me` row as `folder_id` and `archived_at` and are exactly as
     * private.
     */
    @SerialName("pinned") val pinned: Boolean = false,
    @SerialName("muted_until") val mutedUntil: String? = null,
    @SerialName("participants") val participants: List<WireParticipant> = emptyList(),
    /*
     * The group aggregate, NULLABLE on purpose rather than `Long = 0`.
     *
     * `0` is a legitimate value for both min_* — a member who has just joined sits at watermark
     * 0 — so a non-null default cannot distinguish "the aggregate is zero" from "this payload
     * predates the aggregate", and an older server would silently zero a correct local value.
     * Null means the server did not say; `upsertConversation` keeps whatever it already had.
     *
     * `min_*` is the MIN over every CURRENT participant including the requester.
     */
    @SerialName("member_count") val memberCount: Long? = null,
    @SerialName("min_read_seq") val minReadSeq: Long? = null,
    @SerialName("min_delivered_seq") val minDeliveredSeq: Long? = null,
    /*
     * The disappearing timer: a conversation fact the server owns, seconds, null is off. The
     * delta is authoritative, so the upsert writes it verbatim like `folder_id`.
     * Additive-defaulted per the older-payload rule.
     */
    @SerialName("disappear_seconds") val disappearSeconds: Long? = null,
    /*
     * The two group permission flags: conversation facts the server owns, for which the delta
     * is authoritative — the composer gates on `membersCanSend` + own role, the details screen
     * on `membersCanEditInfo`. Additive-defaulted to the server's own column defaults, so an
     * older payload decodes to today's behaviour.
     */
    @SerialName("members_can_send") val membersCanSend: Boolean? = null,
    @SerialName("members_can_edit_info") val membersCanEditInfo: Boolean? = null,
    /*
     * Organisation. Both are read from the requester's own `participants` row — the same `JOIN
     * participants p … p.user_id = :me` that scopes `pinned` and `muted_until`, which the
     * serialiser emits beside them on this row — so they are per-participant facts and no other
     * participant can observe them.
     */
    @SerialName("folder_id") val folderId: String? = null,
    @SerialName("archived_at") val archivedAt: String? = null,
    /*
     * The message-request pair. Two keys out of one server column, because two readers see two
     * different truths of `participants.accepted_at`: [request] is "somebody I have no tie to
     * opened this and I have not answered", [pending] is "the person I wrote to has not
     * answered yet". `ConversationSerialiser` tests `request` first, so the two are mutually
     * exclusive by construction and no client has to work out which side it is on.
     */
    @SerialName("request") val request: Boolean = false,
    @SerialName("pending") val pending: Boolean = false,

    /*
     * The cross-device draft, read from the same `JOIN participants p … p.user_id = :me` row as
     * [pinned], [folderId] and [archivedAt] and every bit as private — the serialiser's second
     * statement, the participant sub-rows every group member can see, does not select either
     * column, so one member's half-written sentence is unreachable from another's response by
     * construction.
     *
     * Absent when there is no draft, never a present null, and here that difference is
     * load-bearing rather than a style the parser papers over.
     */
    @SerialName("draft") val draft: String? = null,
    @SerialName("draft_updated_at") val draftUpdatedAt: String? = null,
    /*
     * Mark as unread: read from my own participant row, always present on a current server.
     * Absent (an older server) decodes to false. Written verbatim, because the delta is
     * authoritative for my own row (`folder_id`'s rule).
     */
    @SerialName("marked_unread") val markedUnread: Boolean = false,
)

/**
 * The `attachment` object on a `media`/`voice` message row — a `MessageSerialiser` addition on
 * the server, decoded here rather than produced. Absent entirely for `text`, `system` and
 * tombstoned rows, whatever their type — never `"attachment": null`. [WireMessage.attachment]
 * and [MsgAck.attachment] both carry it the same way.
 */
@Serializable
data class WireAttachment(
    @SerialName("id") val id: String,
    @SerialName("kind") val kind: String,
    @SerialName("mime") val mime: String,
    @SerialName("size") val size: Long,
    @SerialName("width") val width: Long? = null,
    @SerialName("height") val height: Long? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("blurhash") val blurhash: String? = null,
    @SerialName("filename") val filename: String? = null,
    @SerialName("evicted") val evicted: Boolean = false,
    @SerialName("animated") val animated: Boolean = false,
    @SerialName("borderless") val borderless: Boolean = false,
)

@Serializable
data class WireReaction(@SerialName("user_id") val userId: String, @SerialName("emoji") val emoji: String)

/**
 * The `link_preview` object on a message row — the fourth sibling beside [WireAttachment],
 * `parent_message_id` and [WireReaction], produced by the same server-side serialiser so it
 * cannot ride one path and not another.
 *
 * Absent entirely when the message holds no preview, never `"link_preview": null` and never an
 * empty object — `reactions`' rule rather than `parent_message_id`'s, because most messages
 * hold none and a null-filled object on every row would pay for a decoration on every message
 * in the system. Absent on a tombstone too, with `attachment` and `reactions`.
 */
@Serializable
data class WireLinkPreview(
    @SerialName("url") val url: String,
    @SerialName("title") val title: String? = null,
    @SerialName("description") val description: String? = null,
    @SerialName("image") val image: String? = null,
)

@Serializable
data class WireMessage(
    @SerialName("id") val id: String,
    /*
     * Optional, because the server sends the conversation id ONCE on the container and not on
     * every message: a sync batch carries `cid` and a socket frame carries it in the envelope.
     * Requiring it here made every `/sync` response fail to deserialise with
     * `MissingFieldException: Field 'conversation_id' is required`, which SyncEngine's
     * runCatching swallowed -- so message sync silently applied nothing, forever, with no
     * cursor movement and no log line. Callers pass the container's id as the fallback.
     */
    @SerialName("conversation_id") val conversationId: String? = null,
    /*
     * Nullable, because a `system` message has NO SENDER. The server enforces that with
     * `messages_system_is_unattributed` and emits `"sender_id": null` on both `/sync` and
     * `msg.new`.
     */
    @SerialName("sender_id") val senderId: String? = null,
    @SerialName("client_id") val clientId: String? = null,
    @SerialName("parent_message_id") val parentMessageId: String? = null,
    /** The album this message was sent in, or null: every server row carries it. */
    @SerialName("album_id") val albumId: String? = null,
    @SerialName("seq") val seq: Long? = null,
    @SerialName("rev") val rev: Long? = null,
    @SerialName("type") val type: String = "text",
    @SerialName("body") val body: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("edited_at") val editedAt: String? = null,
    @SerialName("deleted_at") val deletedAt: String? = null,
    // See WireAttachment's doc comment: absent entirely for text/system/tombstoned rows, never
    // a present `null`, and nullable-with-default here for the same reason.
    @SerialName("attachment") val attachment: WireAttachment? = null,
    /*
     * The complete reaction list for this row, absent entirely when empty and on every
     * tombstone — the `attachment` key's own rule, for the same ~16-bytes-times-200-rows
     * reason.
     *
     * The list is authoritative and full, never a delta. Whatever arrives replaces the local
     * rows wholesale, which is what makes a tombstone clear reactions with no special case: it
     * carries no list, and replace-with-nothing is the clearing rule already.
     */
    @SerialName("reactions") val reactions: List<WireReaction>? = null,
    /*
     * The link preview for this row, absent entirely when there is none and on every tombstone
     * — the `attachment` and `reactions` rule, for the same reason.
     *
     * `null` here is authoritative, exactly as an absent `reactions` is. It means "this message
     * holds no preview", and the apply path turns it into a `deletePreview` rather than into
     * "leave whatever is there alone" — which is what makes a tombstone drop its card and a
     * server-side removal converge, with no deletion tracking and no separate reconciliation.
     */
    @SerialName("link_preview") val linkPreview: WireLinkPreview? = null,
    /*
     * The poll on a `type = "poll"` row, absent entirely on every other type and on every
     * tombstone — the `attachment`, `reactions` and `link_preview` rule, for their reason.
     */
    @SerialName("poll") val poll: WirePoll? = null,
    /*
     * The resolved mention list: user ids as strings, absent when the message mentions nobody
     * and on every tombstone. The EIGHTH field, safe on the one clause all seven before it were
     * safe on — additive, nullable-with-default — and [WireAttachment]'s warning still stands
     * for the field that is not.
     *
     * The server is the authority on resolution; nothing on this side re-parses a body to
     * decide who was mentioned. Absent and `[]` are the same state, the reactions rule.
     */
    @SerialName("mentions") val mentions: List<String>? = null,
    /*
     * The pin: present while pinned, absent otherwise — and absence is authoritative, which is
     * the whole of "an unpin converges" on the sync path. The NINTH field, safe on the same one
     * clause as its eight predecessors: additive, nullable-with-default.
     */
    @SerialName("pinned") val pinned: WirePin? = null,
    /*
     * The contact card: a live reference the server resolves to the current profile at
     * serialisation. The stored copy on this side is a fallback for a user this device has
     * never synced; the renderer prefers the local `user` row. TENTH field, same one safe
     * clause.
     */
    @SerialName("contact") val contact: WireContact? = null,
    /** The static location. ELEVENTH field, same clause. */
    @SerialName("location") val location: WireLocation? = null,
    /*
     * The expiry stamp. TWELFTH field, same clause — and IMMUTABLE once present: it exists so a
     * bubble can draw the timer glyph, and convergence never reads it. Disappearance itself
     * arrives as the ordinary tombstone, by rev.
     */
    @SerialName("expires_at") val expiresAt: String? = null,
    /*
     * The sticker reference. THIRTEENTH field, same clause, and IMMUTABLE like the expiry: a
     * message shows one sticker forever, so there is no update frame and no update path.
     */
    @SerialName("sticker") val sticker: WireSticker? = null,
)

/**
 * A sticker message's reference, resolved server-side to what a renderer needs before a byte
 * arrives: the id the bytes route takes, and the dimensions the bubble occupies — the media
 * renderer's sized-before-fetched rule, applied to catalog.
 */
@Serializable
data class WireSticker(
    @SerialName("id") val id: String,
    @SerialName("pack_id") val packId: String? = null,
    @SerialName("width") val width: Long = 0,
    @SerialName("height") val height: Long = 0,
    @SerialName("animated") val animated: Boolean = false,
    @SerialName("emoji") val emoji: String? = null,
)

/** `GET /stickers` — the whole curated catalog, complete on every response. */
@Serializable
data class WireStickerCatalog(@SerialName("packs") val packs: List<WireStickerPack> = emptyList())

@Serializable
data class WireStickerPack(
    @SerialName("id") val id: String,
    @SerialName("key") val key: String,
    @SerialName("title") val title: String,
    @SerialName("attribution") val attribution: String? = null,
    @SerialName("license_url") val licenseUrl: String? = null,
    @SerialName("license_text") val licenseText: String? = null,
    @SerialName("stickers") val stickers: List<WireSticker> = emptyList(),
)

/**
 * One story on the wire: the snapshot's unit. `viewed` is the REQUESTER'S truth, derived
 * server-side — which is what lets the client keep no story tables at all. `viewCount` rides
 * only `mine`.
 */
@Serializable
data class WireStory(
    @SerialName("id") val id: Long,
    @SerialName("kind") val kind: String,
    @SerialName("width") val width: Long = 0,
    @SerialName("height") val height: Long = 0,
    @SerialName("body") val body: String? = null,
    @SerialName("palette") val palette: Int? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("viewed") val viewed: Boolean = false,
    @SerialName("view_count") val viewCount: Int? = null,
)

@Serializable
data class WireStoryPeer(@SerialName("user") val user: WireUser, @SerialName("stories") val stories: List<WireStory> = emptyList())

/** `GET /stories` — the whole visible world, complete on every response. */
@Serializable
data class WireStorySnapshot(
    @SerialName("mine") val mine: List<WireStory> = emptyList(),
    @SerialName("peers") val peers: List<WireStoryPeer> = emptyList(),
)

@Serializable
data class WireStoryViewer(
    @SerialName("user_id") val userId: String,
    @SerialName("username") val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("viewed_at") val viewedAt: String? = null,
    @SerialName("deleted") val deleted: Boolean = false,
)

@Serializable
data class WireStoryViewers(@SerialName("viewers") val viewers: List<WireStoryViewer> = emptyList())

@Serializable
data class StoryResponse(@SerialName("story") val story: WireStory)

/** `POST /stories` for the text kind. */
@Serializable
data class TextStoryRequest(@SerialName("body") val body: String, @SerialName("palette") val palette: Int)

/** Who a contact card names, resolved server-side at read time. */
@Serializable
data class WireContact(
    @SerialName("user_id") val userId: String,
    @SerialName("username") val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("deleted") val deleted: Boolean = false,
)

/**
 * A static coordinate with an optional label. Floats on the wire by the serialiser's own cast
 * — pgsql's numeric would otherwise arrive as a string.
 */
@Serializable
data class WireLocation(
    @SerialName("lat") val lat: Double,
    @SerialName("lng") val lng: Double,
    @SerialName("label") val label: String? = null,
)

/** Who pinned a message and when. `by` is the reactions register: a string id. */
@Serializable
data class WirePin(@SerialName("by") val by: String, @SerialName("at") val at: String? = null)

/**
 * A poll's whole state on the wire: what the options were, who chose each, and whether the
 * author has closed it. The question is not here — it is the message's ordinary `body`, which
 * is what lets search, the chat-list preview and the edit rules treat a poll as the ordinary
 * message it is.
 *
 * `voters` and not a count. The payload is recipient-independent — one serialisation broadcast
 * to every channel, [WireReaction]'s rule — so "did I vote" cannot be a field on it. The
 * renderer derives it by looking for this device's own id, exactly as the reaction chip does,
 * and derives the count by taking the list's length.
 */
@Serializable
data class WirePollOption(@SerialName("label") val label: String, @SerialName("voters") val voters: List<String> = emptyList())

@Serializable
data class WirePoll(
    @SerialName("options") val options: List<WirePollOption> = emptyList(),
    @SerialName("multi") val multi: Boolean = false,
    /** The instant the author closed it; null while it still accepts votes. */
    @SerialName("closed_at") val closedAt: String? = null,
)

@Serializable
data class WireDevice(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String? = null,
    @SerialName("platform") val platform: String = "android",
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("current") val current: Boolean = false,
)

// --- request payloads -------------------------------------------------------

@Serializable
data class SendPayload(
    @SerialName("type") val type: String = "text",
    @SerialName("body") val body: String? = null,
    /**
     * Required on `media` and `voice`, forbidden on `text`. Written into an already-queued
     * send row by the `att.upload` acknowledgement rather than at compose time, because at
     * compose time no attachment exists yet.
     */
    @SerialName("attachment_id") val attachmentId: String? = null,
    /**
     * The message this one replies to, a server message id. Optional everywhere; omitted
     * entirely when absent, which `explicitNulls = false` (Json.kt) does for a null.
     *
     * The ack does not echo it, unlike `attachment` — the one deliberate asymmetry between the
     * two. The server derives an attachment's kind, mime, size and dimensions from bytes the
     * client could not have known, whereas the parent is a value the caller supplied and
     * already holds on its own pending row, so echoing it would be redundancy with a drift
     * risk and no reader.
     */
    @SerialName("parent_message_id") val parentMessageId: String? = null,
    /**
     * The instant a scheduled send is to be promoted — a request field, present only on a park.
     */
    @SerialName("scheduled_at") val scheduledAt: String? = null,
    /**
     * The poll a `type = "poll"` send carries — the options and the multi-select flag. The
     * QUESTION is not here: it is [body], because a poll's question is the ordinary message
     * body on both sides.
     *
     * Required on `poll` and forbidden everywhere else, which is the `attachment_id` rule for
     * the governed types restated.
     */
    @SerialName("poll") val poll: SendPollPayload? = null,
    /** The contact card a `type = "contact"` send names. */
    @SerialName("contact") val contact: SendContactPayload? = null,
    /** The coordinate a `type = "location"` send carries. */
    @SerialName("location") val location: SendLocationPayload? = null,
    /** The sticker a `type = "sticker"` send names. */
    @SerialName("sticker") val sticker: SendStickerPayload? = null,
    /**
     * The album this photo or video was sent in: a lowercase UUID the composer mints once per
     * send of two or more visual items, carried by each of them. Omitted when null, which
     * `explicitNulls = false` does, so every other send is byte-identical.
     */
    @SerialName("album_id") val albumId: String? = null,
)

@Serializable
data class SendContactPayload(@SerialName("user_id") val userId: String)

@Serializable
data class SendLocationPayload(
    @SerialName("lat") val lat: Double,
    @SerialName("lng") val lng: Double,
    @SerialName("label") val label: String? = null,
)

/** The one field a sticker send carries: which catalog row. */
@Serializable
data class SendStickerPayload(@SerialName("id") val id: String)

/**
 * The poll half of a `poll` send. `voters` and `closed_at` are absent by construction: a poll
 * is created with no votes and open, and a client that could assert either would be asserting
 * something only the server can know.
 */
@Serializable
data class SendPollPayload(@SerialName("options") val options: List<String>, @SerialName("multi") val multi: Boolean = false)

/**
 * The `msg.vote` outbox row's payload — the voter's whole option set, never a delta.
 *
 * That is the same desired-end-state discipline [ReactPayload] and [StarPayload] hold, and for
 * their reason: an at-least-once outbox replays, and a set re-sent leaves the server where one
 * application would have, whereas a toggle replayed twice self-cancels and the user's vote
 * silently vanishes. An empty list is a legitimate value — it is a retraction.
 */
@Serializable
data class VotePayload(@SerialName("options") val options: List<Int> = emptyList())

/** The `msg.pin` outbox payload — [StarPayload]'s shape for the shared pin. */
@Serializable
data class PinPayload(@SerialName("pinned") val pinned: Boolean)

/**
 * The `conv.set_marked` outbox payload: the chat's desired mark. `marked` goes out as `POST
 * /unread`; not marked goes out as `POST /read` at [seq], which reads to there and clears the
 * server's flag even when it moves nothing.
 */
@Serializable
data class MarkPayload(@SerialName("marked") val marked: Boolean, @SerialName("seq") val seq: Long = 0)

/**
 * The `att.upload` outbox row's `payload` — the one payload on this client that is not an
 * envelope `d` object and never reaches any wire. It is a local descriptor: where the staged
 * bytes are, where the thumbnail is, and [meta], which is the single JSON part the multipart
 * upload actually sends.
 *
 * Both paths are absolute paths under `filesDir/outbox/` and NOT under `cacheDir` — see
 * [chat.skein.platform.MediaPlatform] for why that distinction is load-bearing.
 */
@Serializable
data class UploadPayload(
    @SerialName("path") val path: String,
    @SerialName("thumb_path") val thumbPath: String? = null,
    @SerialName("meta") val meta: AttachmentMeta,
)

/**
 * The `meta` part of `POST /api/v1/attachments`, serialised to JSON as one multipart field.
 *
 * [uploadKey] is a distinct UUID, minted at compose time, and is NOT the message's `client_id`.
 */
@Serializable
data class AttachmentMeta(
    @SerialName("upload_key") val uploadKey: String,
    @SerialName("kind") val kind: String,
    @SerialName("width") val width: Long? = null,
    @SerialName("height") val height: Long? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("blurhash") val blurhash: String? = null,
    /**
     * Original quality: `true` asks the server to skip its downscale, which is `null` where
     * `image_max_edge` would have been at `CreateAttachment` step 9. It is accepted and
     * ignored for every kind but `image`, because video, documents and voice are pass-through
     * already.
     *
     * It is an instruction about this request and not a property of the stored file, so
     * nothing persists it: no column on `attachments`, no field on `WireAttachment`, no
     * migration. Where it would be interesting it is derivable (`max(width, height) >
     * image_max_edge`), and where that test is inconclusive the two paths produced identical
     * bytes.
     */
    @SerialName("original") val original: Boolean = false,
    /**
     * The sender's own name for the file — read from `OpenableColumns.DISPLAY_NAME` by the
     * document picker and by nothing else, so it is null for a photo, a video and a voice
     * note.
     *
     * Advisory in the strongest sense this wire has. `CreateAttachment` puts it through
     * `Text::filename()` and stores the result, and that is the whole of its effect: it does
     * not decide the kind, the media type, the cap applied, the storage key, or how the bytes
     * are later served, every one of which the server derives from the bytes. The server's
     * sanitised form comes back on [WireAttachment.filename] and overwrites this device's
     * copy, exactly as it does for `kind`, `mime` and the dimensions.
     */
    @SerialName("filename") val filename: String? = null,
    @SerialName("borderless") val borderless: Boolean = false,
)

/**
 * The `att.derive` outbox row's `payload` — [UploadPayload]'s sibling, and the second payload
 * on this client that is not an envelope `d` object and never reaches any wire. The one value a
 * derive needs is the source attachment's server id, and it travels as a route segment rather
 * than as a body: `POST /attachments/{id}/derive` takes no request body at all.
 */
@Serializable
data class DerivePayload(@SerialName("source_attachment_id") val sourceAttachmentId: String)

/**
 * `POST /api/v1/attachments` answers `{"attachment": {…}}` on both `201` and `200`.
 *
 * Also the decoder for `POST /attachments/{id}/derive`, which answers `201` with the same
 * ordinary nine-key attachment object — which is the point: a derived attachment is
 * indistinguishable in shape from an uploaded one, so a forward needs no second decoder and no
 * second local shape, and nothing on this client can tell the two apart.
 */
@Serializable
data class UploadResponse(@SerialName("attachment") val attachment: WireAttachment)

@Serializable
data class EditPayload(@SerialName("body") val body: String)

/**
 * The `msg.react` outbox row's `payload`, where absent means clear: `{"emoji":"👍"}` sets, `{}`
 * clears. [SkeinJson]'s `explicitNulls = false` is what makes the two shapes distinct on the
 * way out, and the default on the way back in.
 */
@Serializable
data class ReactPayload(@SerialName("emoji") val emoji: String? = null)

/**
 * The `msg.star` outbox row's `payload` — [ReactPayload]'s local descriptor with a boolean in
 * place of the nullable emoji, and it never crosses a network boundary either.
 *
 * `starred` is required and explicit, deliberately unlike [ReactPayload]'s meaningful omission.
 * A react's payload has two shapes because a cleared reaction has nothing to name; a star's has
 * one value with two states, and defaulting it would make a truncated or hand-edited row decode
 * as "unstar" — the direction that silently discards the user's mark. There is no ambiguity to
 * permit, so none is permitted.
 */
@Serializable
data class StarPayload(@SerialName("starred") val starred: Boolean)

/**
 * One row of `GET /messages/{id}/receipts`: who this message reached and who has read it,
 * derived against that one message's `seq`.
 *
 * [userId] is a `String` like every other id on this wire even though the server emits it as a
 * bare JSON number; `SkeinJson`'s `isLenient` is what parses `7` into `"7"` — the same note
 * [WireReaction] carries, for the same server-side `(int)` cast.
 */
@Serializable
data class WireReceipt(
    @SerialName("user_id") val userId: String,
    @SerialName("delivered") val delivered: Boolean = false,
    @SerialName("read") val read: Boolean = false,
    @SerialName("read_at") val readAt: String? = null,
)

/**
 * `GET /messages/{id}/receipts` — a bare body like every other plain read on this API, and
 * unpaginated on the roster route's own argument: the 500-participant cap is the bound, and a
 * cursor for a list that cannot exceed one page is a second thing to get wrong.
 *
 * An empty [recipients] is a real state rather than an error — a group everyone else has left,
 * and Saved Messages, both reach it — so the sheet must render it in words. A 404 means "not
 * your message", "not a participant" and "no such message" indistinguishably, which is the
 * server's construction and not something a client should try to tell apart.
 */
@Serializable
data class ReceiptsResponse(@SerialName("recipients") val recipients: List<WireReceipt> = emptyList())

/**
 * `PUT`/`DELETE /messages/{id}/reaction` answer the same three keys, inside the house
 * envelope: the message's new `rev` and its complete, authoritative reaction list.
 *
 * No `seq`. A reaction is not an edit: it allocates a revision on its message and changes
 * neither the conversation's sequence nor the message's position — which is exactly why the
 * acknowledgement cannot go through `applyMessageAck`.
 */
@Serializable
data class MsgReactResult(
    @SerialName("message_id") val messageId: String,
    @SerialName("rev") val rev: Long,
    @SerialName("reactions") val reactions: List<WireReaction> = emptyList(),
)

@Serializable
data class SeqPayload(@SerialName("seq") val seq: Long)

@Serializable
data class TypingPayload(@SerialName("on") val on: Boolean)

@Serializable
data class DeviceRegistration(
    @SerialName("name") val name: String,
    @SerialName("platform") val platform: String = "android",
    @SerialName("push_token") val pushToken: String? = null,
)

@Serializable
data class AuthStartRequest(@SerialName("email") val email: String)

@Serializable
data class AuthVerifyRequest(
    @SerialName("email") val email: String,
    @SerialName("code") val code: String,
    @SerialName("device") val device: DeviceRegistration,
    /*
     * The optional second factor. Absent on every ordinary sign-in; `SkeinJson`'s
     * `explicitNulls = false` drops the key entirely, so an unarmed account's request is
     * byte-identical to what it always was. The server answers `409 pin_required` without
     * consuming the code, so the client resubmits this same request with the pin filled in.
     */
    @SerialName("pin") val pin: String? = null,
    /**
     * States that the policy line (`EmailStep`'s `auth_policy_line`) was on the screen the
     * person continued from.
     */
    @SerialName("policy_accepted") val policyAccepted: Boolean = true,
)

@Serializable
data class ProfileRequest(@SerialName("username") val username: String, @SerialName("display_name") val displayName: String)

/**
 * `DELETE /users/me`'s body: the typed confirmation exactly as the field held it. The server
 * trims it, removes one leading `@` and compares case- insensitively, so this carries the raw
 * text rather than a client-side guess at what the server wants —
 * [chat.skein.data.matchesAccountConfirmation] only GATES the confirm button and is never
 * applied to what is sent.
 */
@Serializable
data class DeleteAccountRequest(@SerialName("confirm") val confirm: String)

/**
 * `POST /me/consent`'s body: [version] is the `policy_version` the policy notice was shown
 * for. The server stores it and discharges the obligation only when it is `>=` the configured
 * one — it decides what is owed, never this client.
 */
@Serializable
data class RecordConsentRequest(@SerialName("version") val version: Int)

@Serializable
data class PinnedRequest(@SerialName("pinned") val pinned: Boolean)

// `/devices/me/push-token`, `/muted`, `/disappear` and a group's `/avatar` are built by
// `SkeinApi.keyed`: a clear needs an explicit null, which `SkeinJson` drops from a request
// class.

/**
 * `PUT /conversations/{id}/draft`'s answer — the one write on this client whose REFUSAL has to
 * reach the caller.
 *
 * The endpoint answers `200 {"stored": true|false}` rather than a bare `204`, because a refusal
 * is not an error (an older stamp is what typing on two devices looks like, and a 4xx would
 * spend the client-error budget that revokes this device) but it is not nothing either:
 * `ConversationViewModel.pushDraft` sets `draft_synced` from this bit, that column is the whole
 * gate on a draft-less delta clearing the row, and a 1 written for text the server dropped is a
 * sentence deleted on the next delta.
 */
@Serializable
data class DraftAck(@SerialName("stored") val stored: Boolean = false)

/*
 * `PATCH /me/profile` has NO request class, deliberately.
 *
 * The server reads `only(['display_name', 'about'])`, so an absent key means unchanged and a
 * present `null` clears — and `SkeinJson` sets `explicitNulls = false`, which drops a null
 * property from the body entirely. A `@Serializable` class here would therefore make "clear my
 * about text" indistinguishable on the wire from "leave it alone", with a 200 and no symptom.
 * `SkeinApi.updateProfile` builds a [kotlinx.serialization.json.JsonObject] instead, where an
 * explicit null is data rather than an absent property — the same trap and the same fix as
 * `ConversationRepository.folderPayload`.
 */

/**
 * `GET /blocks` — the caller's own block list, wrapped with the user records it names.
 *
 * The `{rows, users}` shape [RosterResponse] already takes, for its reason: a Privacy screen
 * renders the whole list from one response instead of a request per entry, through one parser.
 */
@Serializable
data class BlocksResponse(
    @SerialName("blocks") val blocks: List<WireBlock> = emptyList(),
    @SerialName("users") val users: List<WireUser> = emptyList(),
)

/**
 * One block: the blocked user's id and when it was set. The blocker is always the caller,
 * which is why there is no field for them — a directed pair whose blocker side is implied by
 * the route being `/blocks` and not `/blocks?blocker=`. No reason, no expiry, no device.
 */
@Serializable
data class WireBlock(@SerialName("user_id") val userId: String, @SerialName("created_at") val createdAt: String? = null)

/**
 * `POST /folders` and `PATCH /folders/{id}` — one field, both verbs.
 *
 * The name is validated server-side by `DisplayNames`, the one name validator in the system,
 * so there is no second copy of the 50-code-point bound or the control/bidi character set here
 * to drift from it. Folder management is online-only and never enters the outbox: creating a
 * folder needs its server id before anything can be filed into it, and a `folder.create` that
 * drains three hours later creates a folder the user has forgotten they wanted.
 */
@Serializable
data class FolderNameRequest(@SerialName("name") val name: String)

/**
 * `PATCH /folders` — the whole strip in one request rather than one per drag, which is what
 * makes the `folders` limiter's 30/min generous rather than tight.
 *
 * `Long`, not `String`, and this is the one place on this client where a server id is not
 * carried as text: the server validates `order.*` as `integer|min:1` and `WITH ORDINALITY`
 * turns the array's ORDER into the positions, so the request body is the answer. The caller
 * converts at the boundary ([SkeinApi.reorderFolders]), exactly as
 * `ConversationRepository.folderPayload` does for `folder_id`.
 */
@Serializable
data class ReorderFoldersRequest(@SerialName("order") val order: List<Long>)

@Serializable
data class CreateConversationRequest(@SerialName("type") val type: String = "dm", @SerialName("peer_user_id") val peerUserId: String)

/**
 * `POST /conversations/groups`.
 *
 * [creationKey] is required and client-minted, one per create attempt, reused verbatim on
 * retry. It is what makes creation idempotent: a lost 201 must not be able to mint a second
 * group full of the same five hundred people, and the key cannot ride on the `group_created`
 * system message because system messages carry no `client_id`. The server constrains it to ≤ 64
 * printable ASCII characters, which a UUID satisfies.
 */
@Serializable
data class CreateGroupRequest(
    @SerialName("title") val title: String,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("usernames") val usernames: List<String> = emptyList(),
    @SerialName("creation_key") val creationKey: String,
)

/** One target per call. */
@Serializable
data class AddParticipantRequest(@SerialName("username") val username: String)

/** Promote and demote through one route, one handler, one field. */
@Serializable
data class SetRoleRequest(@SerialName("role") val role: String)

@Serializable
data class SetTitleRequest(@SerialName("title") val title: String)

/** Null and empty both CLEAR — the server normalises whitespace-only to null. */
@Serializable
data class SetDescriptionRequest(@SerialName("description") val description: String?)

/** One setting per call, admin-only: `members_can_send` | `members_can_edit_info`. */
@Serializable
data class SetPermissionRequest(@SerialName("setting") val setting: String, @SerialName("value") val value: Boolean)

/** `GET`/`PUT /conversations/{id}/invite` — null means no active code. */
@Serializable
data class InviteCodeResponse(@SerialName("code") val code: String? = null)

@Serializable
data class InvitePreview(
    @SerialName("title") val title: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    @SerialName("member_count") val memberCount: Long = 0,
)

/** `GET`/`PUT /me/read-receipts` and `GET /me/pin` — one boolean either way. */
@Serializable
data class EnabledResponse(@SerialName("enabled") val enabled: Boolean)

@Serializable
data class EnabledRequest(@SerialName("enabled") val enabled: Boolean)

@Serializable
data class PinRequest(@SerialName("pin") val pin: String)

/**
 * One line of a problem report.
 *
 * Three fields, and the closed shape is the point. The server refuses any entry carrying a
 * `body`, `preview`, `text`, `message` or `content` key — case-insensitively, with a 422 — and
 * refuses rather than scrubs precisely so a client that started sending bodies discovers it in
 * its own tests. A data class with no content-bearing field is what makes that refusal
 * unreachable from here instead of merely unlikely, so widening it is the change that must
 * never be made casually: one `text` field would 422 every report this client sends.
 */
@Serializable
data class ProblemReportEntry(
    @SerialName("level") val level: String,
    @SerialName("event") val event: String,
    @SerialName("at") val at: Long,
)

/**
 * `POST /problem-reports`. [entries] is required and may not be empty — Laravel's `required`
 * rule refuses a zero-length array exactly as it refuses an absent key — so a client with no
 * log of its own still sends one synthetic line rather than `[]`.
 *
 * The three optional strings are dropped from the payload when null by `SkeinJson`'s
 * `explicitNulls = false`, which is why they are nullable rather than defaulted to a word
 * meaning "we didn't say".
 */
@Serializable
data class ProblemReportRequest(
    @SerialName("entries") val entries: List<ProblemReportEntry>,
    @SerialName("note") val note: String? = null,
    @SerialName("app_version") val appVersion: String? = null,
    @SerialName("platform") val platform: String? = null,
    @SerialName("os_version") val osVersion: String? = null,
)

/** `201` from `POST /problem-reports`: the id support greps and the user quotes. */
@Serializable
data class ProblemReportResponse(@SerialName("report_id") val reportId: Long)

/**
 * `POST /reports` — reporting a person, not the software.
 *
 * Its neighbour [ProblemReportRequest] uploads a debug ring buffer about the app; this names
 * somebody. They share a `report_id` response key deliberately, so both clients parse one
 * shape, and nothing else — which is exactly why the two request classes sit next to each other
 * with a paragraph between them rather than sharing a field.
 */
@Serializable
data class ReportRequest(
    @SerialName("reported_user_id") val reportedUserId: String,
    @SerialName("reason") val reason: String,
    @SerialName("conversation_id") val conversationId: String? = null,
    @SerialName("message_id") val messageId: String? = null,
    @SerialName("note") val note: String? = null,
)

/**
 * `201` from `POST /reports` — `ProblemReportResponse`'s key, so the two report gestures on
 * this client parse one shape.
 */
@Serializable
data class ReportResponse(@SerialName("report_id") val reportId: Long)

// --- responses --------------------------------------------------------------

/**
 * No `consent_owed`: the server stopped sending it, and a server that still did would be
 * ignored — `SkeinJson.ignoreUnknownKeys` decodes and discards an undeclared key. Agreement is
 * recorded IN [AuthVerifyRequest.policyAccepted], in the same request that creates the session,
 * so there is nothing here for this client to act on.
 */
@Serializable
data class AuthVerifyResponse(
    @SerialName("token") val token: String,
    @SerialName("device") val device: WireDevice,
    @SerialName("user") val user: WireUser? = null,
    @SerialName("needs_profile") val needsProfile: Boolean = false,
)

@Serializable
data class ProfileResponse(@SerialName("user") val user: WireUser)

@Serializable
data class DeviceListResponse(@SerialName("devices") val devices: List<WireDevice> = emptyList())

@Serializable
data class ConversationResponse(
    @SerialName("conversation") val conversation: WireConversation,
    @SerialName("users") val users: List<WireUser> = emptyList(),
)

/**
 * `GET /conversations/{id}/participants`. The full roster, bounded by the 500-member cap, so
 * there is no pagination — the cap is the bound. The profiles ride along, because with one
 * participant on a group's delta row a newly-visible group would otherwise render every sender
 * as "Someone".
 */
@Serializable
data class RosterResponse(
    @SerialName("participants") val participants: List<WireParticipant> = emptyList(),
    @SerialName("users") val users: List<WireUser> = emptyList(),
    /*
     * The group description rides the ROSTER, not the conversation row: the chat list never
     * renders it and that payload's byte budget is a deliberate pin. The details screen opens
     * with this request, so the text is fresh exactly when it becomes visible, and it lives in
     * view-model state rather than in a local column — nothing else reads it.
     */
    @SerialName("description") val description: String? = null,
)

/**
 * `GET /users?username=` — exact match, case-insensitive, `404` for both "no such user" and
 * "provisional account" (the non-disclosure rule `POST /conversations` already applies).
 */
@Serializable
data class UserResponse(@SerialName("user") val user: WireUser)

/**
 * `GET /users?ids=` — scoped to users sharing a conversation with the requester, ≤ 100 ids. It
 * exists to resolve a `sender_id` with no local profile: a departed member's old messages,
 * which the roster endpoint by definition cannot cover.
 */
@Serializable
data class UserListResponse(@SerialName("users") val users: List<WireUser> = emptyList())

/**
 * One `GET /search` result: a message row wrapped with the conversation it belongs to.
 *
 * The wrapper exists because [WireMessage.conversationId] is absent on the hot paths —
 * `MessageSerialiser::compose()` deliberately does not emit `conversation_id`, since a sync
 * batch and a `msg.new` frame each carry it once on the container. Widening `compose()` would
 * put ~20 bytes × 200 rows on every `/sync` and every `msg.new`, forever, for a fact the
 * container already carries — a change to the hottest path in the product to save a wrapper on
 * a cold one (reconciliation 12.2(d)).
 */
@Serializable
data class WireSearchHit(@SerialName("cid") val cid: String, @SerialName("message") val message: WireMessage)

/**
 * `GET /search` — a bare body, not an [Envelope]: the envelope is for operations and every
 * plain read on this API already answers plain JSON.
 *
 * `next_cursor` is simply the last row's message id and `has_more` is "the page came back full"
 * — there is no `limit + 1` and no total. Paging with it counts against the same search bucket,
 * so paging cannot escape the limit.
 */
@Serializable
data class SearchResponse(
    @SerialName("results") val results: List<WireSearchHit> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
data class ConversationDeltaResponse(
    @SerialName("server_time") val serverTime: String? = null,
    @SerialName("next_since") val nextSince: String? = null,
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("conversations") val conversations: List<WireConversation> = emptyList(),
    @SerialName("users") val users: List<WireUser> = emptyList(),
    @SerialName("badge") val badge: Long = 0,
    @SerialName("removed") val removed: List<String> = emptyList(),
    /**
     * The requester's complete folder set, on every page of every response including an empty
     * one.
     *
     * Defaulted, so a response from a server that predates folders decodes to an empty list
     * rather than throwing — and an empty list is also the honest value for a user who has
     * created none, which costs nothing because the two are the same state: a whole-table
     * replace with nothing in it, over a table that would already be empty.
     */
    @SerialName("folders") val folders: List<WireFolder> = emptyList(),
    /**
     * The policy version this ACCOUNT still owes, present only while it is owed — replaces
     * [AuthVerifyResponse]'s retired `consentOwed` field on this response, which is the one
     * request every boot with a live session already makes, so a handset that stays signed in
     * (never re-authenticating) still learns of a raised version.
     *
     * Named on every page while owed, so a page without it means nothing is owed:
     * [chat.skein.sync.SyncEngine] sets [chat.skein.sync.SyncEngine.policyNotice] from it and
     * clears the notice when it is absent. The client computes nothing from it beyond "show the
     * notice for this number": whether it is owed at all is the server's rule alone.
     */
    @SerialName("policy_version") val policyVersion: Int? = null,
)

/** `since_rev` is exclusive: a cursor of R requests rows whose `rev` is strictly > R. */
@Serializable
data class SyncCursor(@SerialName("cid") val cid: String, @SerialName("since_rev") val sinceRev: Long)

@Serializable
data class SyncRequestPayload(@SerialName("cursors") val cursors: List<SyncCursor>, @SerialName("limit") val limit: Int)

@Serializable
data class SyncBatch(
    @SerialName("cid") val cid: String,
    @SerialName("messages") val messages: List<WireMessage> = emptyList(),
    @SerialName("last_rev") val lastRev: Long = 0,
    @SerialName("last_seq") val lastSeq: Long = 0,
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
data class SyncResponse(
    @SerialName("server_time") val serverTime: String? = null,
    @SerialName("batches") val batches: List<SyncBatch> = emptyList(),
    @SerialName("deferred") val deferred: List<String> = emptyList(),
    @SerialName("dropped") val dropped: List<String> = emptyList(),
)

/** The `msg.ack` body. Byte-identical on a 201 create and a 200 dedupe hit. */
@Serializable
data class MsgAck(
    @SerialName("client_id") val clientId: String,
    @SerialName("message_id") val messageId: String,
    @SerialName("seq") val seq: Long,
    @SerialName("rev") val rev: Long,
    @SerialName("created_at") val createdAt: String? = null,
    /** The album the send carried, echoed; the pending row already holds it. */
    @SerialName("album_id") val albumId: String? = null,
    // Grows the ack from five keys to six for a media/voice send; absent entirely for a text
    // send, never a present `null` — see WireAttachment.
    @SerialName("attachment") val attachment: WireAttachment? = null,
    /** The answer was a `200`: the server already had this message, and kept its body. */
    @Transient val deduped: Boolean = false,
)

/**
 * The park acknowledgement — not a [MsgAck], and not inside an [Envelope].
 *
 * ```
 * 202 Accepted   {"client_id": "…", "scheduled_at": "…", "conversation_id": 91}   first park
 * 200 OK         {"client_id": "…", "scheduled_at": "…", "conversation_id": 91}   replay
 *
 * ```
 */
@Serializable
data class ScheduleAck(
    @SerialName("client_id") val clientId: String,
    @SerialName("scheduled_at") val scheduledAt: String,
    @SerialName("conversation_id") val conversationId: String,
)

/**
 * One row of `GET /conversations/{id}/scheduled` — the caller's own pending parks in one
 * conversation.
 *
 * The endpoint exists for reconciliation rather than for rendering: the pending strip renders
 * from the local `message` table, where the row was written the instant the user composed it,
 * and this is what a freshly-installed device uses to populate that strip. It is deliberately
 * not on the conversation delta — a scheduled message is the composing user's private draft
 * state and putting it on the hottest read in the system to serve a screen they have to open
 * anyway would be paying for it on every poll.
 */
@Serializable
data class WireScheduledMessage(
    @SerialName("client_id") val clientId: String,
    @SerialName("body") val body: String? = null,
    @SerialName("scheduled_at") val scheduledAt: String? = null,
    @SerialName("parent_message_id") val parentMessageId: String? = null,
)

/**
 * `GET /conversations/{id}/scheduled` — a plain read, so a bare body rather than an
 * [Envelope].
 */
@Serializable
data class ScheduledListResponse(@SerialName("scheduled") val scheduled: List<WireScheduledMessage> = emptyList())

/** `PATCH /folders` — `{"folders": […]}`, the whole strip in the order it now holds. */
@Serializable
data class FolderListResponse(@SerialName("folders") val folders: List<WireFolder> = emptyList())

@Serializable
data class MsgEditResult(
    @SerialName("message_id") val messageId: String,
    @SerialName("seq") val seq: Long,
    @SerialName("rev") val rev: Long,
    @SerialName("edited_at") val editedAt: String? = null,
)

@Serializable
data class MsgDeleteResult(
    @SerialName("message_id") val messageId: String,
    @SerialName("seq") val seq: Long,
    @SerialName("rev") val rev: Long,
    @SerialName("deleted_at") val deletedAt: String? = null,
)

/**
 * `POST /broadcasting/auth`'s answer. [channelData] is the raw, still-JSON-encoded string
 * Laravel's `PusherBroadcaster` attaches only for a `presence-`-prefixed channel name — a
 * `private-` subscription's answer carries no such key, which is why this is nullable rather
 * than a second required field. It travels back onto the wire unparsed:
 * [SkeinSocket.subscribeFrame] forwards the exact string, the way every Pusher-protocol client
 * does, because Reverb re-parses it server-side and a client-side round trip through a JSON
 * object could reorder keys or otherwise change the bytes the signature was computed over.
 */
@Serializable
data class BroadcastAuthResponse(@SerialName("auth") val auth: String, @SerialName("channel_data") val channelData: String? = null)

/**
 * `GET /users/{id}/presence`.
 *
 * Three bodies and one status. The route always answers 200 — for a hidden target, a
 * reciprocally blinded requester, a block in either direction, a stranger, and a user id that
 * names nobody.
 */
@Serializable
data class PresenceResponse(@SerialName("presence") val presence: WirePresence)

@Serializable
data class WirePresence(
    @SerialName("state") val state: String,
    /**
     * Present only when [state] is `last_seen`, and already floored to the minute on the way
     * out of the server — the client neither rounds nor un-rounds it.
     */
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
)

/** `GET`/`PUT /me/presence-visibility` — one setting, two values, its own endpoint. */
@Serializable
data class PresenceVisibilityResponse(@SerialName("visibility") val visibility: String)

@Serializable
data class PresenceVisibilityRequest(@SerialName("visibility") val visibility: String)

/**
 * The socket endpoint as the server advertises it — `ws: {key, host, port, scheme}`.
 *
 * Nested, and that nesting is the whole point of this class existing.
 */
@Serializable
data class WsConfig(
    @SerialName("key") val key: String? = null,
    @SerialName("host") val host: String? = null,
    @SerialName("port") val port: Int? = null,
    /**
     * `ws`/`wss` or `http`/`https` — the server's `SKEIN_WS_SCHEME` is not normalised on its
     * way out, so both spellings reach here and the resolver accepts both.
     */
    @SerialName("scheme") val scheme: String? = null,
)

/**
 * What this deployment says about Android updates — `update: {android: {…}}`.
 *
 * Nested for [WsConfig]’s reason and modelled from `ConfigController::__invoke` rather than
 * from anybody’s idea of the shape, which is the mistake that class exists to record. The
 * platform key is not decoration: these are Android `versionCode`s and mean nothing anywhere
 * else — the web client is served fresh on every load and has no build to compare.
 */
@Serializable
data class UpdateConfig(@SerialName("android") val android: AndroidUpdate? = null)

/**
 * The three numbers an Android install is told about itself.
 *
 * [minBuild] is the only value the server can send that stops an app working, and it is the
 * reason the whole block fails open: it is compared with `<` against this install’s own build,
 * and a null — from an old server, a failed request, or an unset variable — leaves every
 * install alone. A client that blocked on an unreadable answer would lock somebody out of their
 * own messages because a deployment forgot an environment variable.
 */
@Serializable
data class AndroidUpdate(
    @SerialName("min_build") val minBuild: Long? = null,
    @SerialName("latest_build") val latestBuild: Long? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
)

/** `GET /config` — what the server tells a client rather than the client compiling it in. */
@Serializable
data class RuntimeConfig(
    @SerialName("ws") val ws: WsConfig? = null,
    /** The public origin the web client is served from, without a trailing slash. */
    @SerialName("web_url") val webUrl: String? = null,
    /**
     * What this deployment says about Android updates, or null from a server too old
     * to say. Consumed by [chat.skein.data.AppUpdate.decide], which treats null as "do
     * nothing".
     */
    @SerialName("update") val update: UpdateConfig? = null,
)
