package chat.skein.data

import chat.skein.db.Attachment
import chat.skein.platform.MediaPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The four `kind` values the server's CHECK constraint admits. */
object AttachmentKind {
    const val IMAGE = "image"
    const val VIDEO = "video"
    const val DOCUMENT = "document"
    const val VOICE = "voice"

    /** The visual kinds: the two that require a thumbnail and a BlurHash. */
    val VISUAL: Set<String> = setOf(IMAGE, VIDEO)

    /**
     * The `message.type` an attachment of this kind produces. `voice` is its own message type
     * because the wire treats it as one — a caption is a valid `body` on `media` and is
     * forbidden on `voice`.
     */
    fun messageType(kind: String): String = if (kind == VOICE) MessageType.VOICE else MessageType.MEDIA
}

object MessageType {
    const val TEXT = "text"
    const val MEDIA = "media"
    const val VOICE = "voice"
    const val SYSTEM = "system"

    const val POLL = "poll"

    const val CONTACT = "contact"
    const val LOCATION = "location"

    const val STICKER = "sticker"
}

/**
 * Everything the compose step knows about a file it has already staged into
 * `filesDir/outbox/{clientId}` — the input to [MessageRepository.sendMedia].
 *
 * These numbers are the client's and are deliberately provisional: the server re-encodes the
 * original and derives the kind from its bytes, and `applyUploadResult` overwrites every one
 * of them with the server's answer when the upload is acked. They exist so the bubble can
 * render at the right aspect ratio before the round trip, not as truth.
 */
data class StagedMedia(
    val kind: String,
    val mime: String,
    val size: Long,
    /** Absolute path under `filesDir/outbox/`. Never under `cacheDir`. */
    val path: String,
    val thumbPath: String? = null,
    val width: Long? = null,
    val height: Long? = null,
    val durationMs: Long? = null,
    val blurhash: String? = null,
    /**
     * The per-send original-quality toggle, which is a fact about the request rather than
     * about the file — which is why it travels here to the upload's `meta` and is stored on no
     * row, on either side. Defaulted false, so every existing construction is unchanged.
     */
    val original: Boolean = false,
    /**
     * The sender's own name for the file, from [chat.skein.platform.PickedMedia.name] — so
     * documents only, and null for every other kind because no other picker reads one.
     *
     * It travels to the upload's `meta` and nowhere else on this device: `insertLocal` has no
     * `filename` argument at all, deliberately. The server sanitises the name on ingest, and
     * `applyUploadResult` writes back the sanitised form — so a sender's chip renders what
     * every other participant will be shown rather than an unsanitised guess that would change
     * the moment the same row arrived back through sync.
     */
    val filename: String? = null,
    val animated: Boolean = false,
    /**
     * The frameless hint: true only for content that passed through unmodified, is
     * "sticker-shaped" (all four corner pixels of frame 0 fully transparent), and is at most
     * 1024 px on its longest edge. The picker and the document chip never set it — a photo
     * from the gallery always gets a frame. It is a layout hint, like [width]/ [height]: it
     * changes how the bubble is drawn and nothing else. Defaulted false.
     */
    val borderless: Boolean = false,
)

/** Download state, derived and never stored. */
enum class AttachmentState {
    /** The original is on this device. */
    HELD,

    /** The server reclaimed the original. It is not coming back; render the evicted label. */
    EVICTED,

    /** Not held, not evicted: a tap fetches it. */
    FETCHABLE,
}

fun Attachment.state(): AttachmentState = attachmentState(local_path, evicted)

/**
 * The same derivation over loose columns, for the joined read.
 *
 * `messagePage` selects the attachment's columns alongside the message's rather than the
 * generated `Attachment` row type, because a bubble needs both in one query and a second
 * lookup per row would put a query behind every visible message. One rule, two shapes of
 * caller: [Attachment.state] delegates here so the ordering of the branches — held beats
 * evicted, always — cannot be written down twice and drift.
 */
fun attachmentState(localPath: String?, evicted: Long): AttachmentState = when {
    localPath != null -> AttachmentState.HELD
    evicted != 0L -> AttachmentState.EVICTED
    else -> AttachmentState.FETCHABLE
}

/** Where the bytes live. */
object MediaPaths {
    const val THUMB_SUFFIX = ".t"

    /** `filesDir/outbox/{name}` — durable until the upload is acknowledged. */
    fun staged(media: MediaPlatform, name: String): String = "${media.outboxDir()}/$name"

    fun stagedThumb(media: MediaPlatform, name: String): String = staged(media, name) + THUMB_SUFFIX

    fun cached(media: MediaPlatform, serverId: String): String = "${media.cacheDir()}/$serverId"

    fun cachedThumb(media: MediaPlatform, serverId: String): String = cached(media, serverId) + THUMB_SUFFIX

    /**
     * `cacheDir/export` — where a conversation export is written.
     *
     * A sibling of `cacheDir/media` rather than a child of it, and derived rather than a second
     * seam method, which is the trade this makes explicit.
     */
    fun exports(media: MediaPlatform): String = media.cacheDir().substringBeforeLast('/') + "/export"
}

/** Bytes transferred out of [total], where a null total means the length is unknown. */
data class TransferProgress(val sent: Long, val total: Long?)

class MediaProgress {
    private val _flow = MutableStateFlow<Map<String, TransferProgress>>(emptyMap())

    val flow: StateFlow<Map<String, TransferProgress>> = _flow.asStateFlow()

    fun publish(clientId: String, sent: Long, total: Long?) {
        _flow.update { it + (clientId to TransferProgress(sent, total)) }
    }

    fun clear(clientId: String) {
        _flow.update { it - clientId }
    }

    fun of(clientId: String): TransferProgress? = _flow.value[clientId]
}
