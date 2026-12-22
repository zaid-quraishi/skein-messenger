package chat.skein.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** The protocol version this client speaks. Checked in exactly one place. */
const val PROTOCOL_VERSION: Int = 1

/**
 * `{v, t, id, cid, d}` — used unchanged as the HTTP request body and the HTTP response body
 * for every client→server call, and as the frame payload for every server→client broadcast.
 * One codec, one set of encode/decode tests, one place where the protocol version is checked.
 *
 * Server-originated frames omit `id`.
 */
@Serializable
data class Envelope(
    @SerialName("v") val v: Int = PROTOCOL_VERSION,
    @SerialName("t") val t: String,
    @SerialName("id") val id: String? = null,
    @SerialName("cid") val cid: String? = null,
    @SerialName("d") val d: JsonElement = JsonObject(emptyMap()),
) {
    val isSupportedVersion: Boolean get() = v == PROTOCOL_VERSION

    companion object {
        fun of(t: String, id: String? = null, cid: String? = null, d: JsonElement = JsonObject(emptyMap())) =
            Envelope(PROTOCOL_VERSION, t, id, cid, d)

        fun decodeOrNull(text: String): Envelope? = runCatching { SkeinJson.decodeFromString<Envelope>(text) }.getOrNull()
    }
}

/** The server→client frame vocabulary. Anything outside it is discarded. */
object FrameType {
    const val MSG_NEW = "msg.new"
    const val MSG_EDIT = "msg.edit"
    const val MSG_DELETE = "msg.delete"
    const val READ_UPDATE = "read.update"
    const val DELIVERED_UPDATE = "delivered.update"

    /** The group aggregate: one frame per advance instead of one per member per advance. */
    const val TICKS_UPDATE = "ticks.update"
    const val TYPING = "typing"
    const val CONN_CLOSE = "conn.close"

    const val CALL_OFFER = "call.offer"
    const val CALL_ANSWER = "call.answer"
    const val CALL_ICE = "call.ice"
    const val CALL_END = "call.end"

    const val REACTION_UPDATE = "reaction.update"

    const val POLL_UPDATE = "poll.update"

    const val PIN_UPDATE = "pin.update"

    const val CONV_CHANGED = "conv.changed"

    /**
     * A constant added above and not added here is discarded, silently.
     * `SkeinSocket.dispatch()` opens with `if (pusherEvent !in KNOWN) return`, before the
     * payload is even looked at — so the `when` arm below it never runs, no log line is
     * written, and the feature works everywhere it is exercised by sync and fails only on the
     * live path, which is the one path no unit test drives. That is the difference between
     * this frame working and appearing to work; keep the two lists in step.
     */
    val KNOWN: Set<String> =
        setOf(
            MSG_NEW,
            MSG_EDIT,
            MSG_DELETE,
            READ_UPDATE,
            DELIVERED_UPDATE,
            TICKS_UPDATE,
            TYPING,
            CONN_CLOSE,
            REACTION_UPDATE,
            POLL_UPDATE,
            PIN_UPDATE,
            CONV_CHANGED,
            CALL_OFFER,
            CALL_ANSWER,
            CALL_ICE,
            CALL_END,
        )
}

/** The client→server operation vocabulary — also the `outbox.op` values. */
object OpType {
    const val MSG_SEND = "msg.send"
    const val MSG_EDIT = "msg.edit"
    const val MSG_DELETE = "msg.delete"

    const val ATT_UPLOAD = "att.upload"

    const val ATT_DERIVE = "att.derive"

    const val MSG_REACT = "msg.react"

    const val MSG_STAR = "msg.star"

    const val MSG_VOTE = "msg.vote"

    const val MSG_POLL_CLOSE = "msg.poll_close"

    const val MSG_PIN = "msg.pin"

    /** Payload `{"folder_id": 7|null}`; `client_id` carries the conversation id. */
    const val CONV_SET_FOLDER = "conv.set_folder"

    /** Payload `{"archived": true|false}`; `client_id` carries the conversation id. */
    const val CONV_SET_ARCHIVED = "conv.set_archived"

    /**
     * Mark as unread / Mark as read, [CONV_SET_ARCHIVED]'s shape: payload [MarkPayload],
     * `client_id` carries the conversation id, so the later mark replaces a queued earlier
     * one. Local only: the wire sees `POST /unread` or `POST /read`.
     */
    const val CONV_SET_MARKED = "conv.set_marked"

    /**
     * Payload `{}`; `client_id` carries the parked message's own `client_id`, which is its
     * `message.local_id` — the same key `msg.edit`, `msg.delete` and `msg.react` use, and the
     * reason cancel needs no `scheduled_id` column and no ack to correlate.
     */
    const val SCHED_CANCEL = "sched.cancel"
    const val SYNC_REQUEST = "sync.request"
    const val READ = "read"
    const val DELIVERED = "delivered"
    const val UNREAD = "unread"
    const val TYPING = "typing"
}

internal fun JsonElement.orEmptyObject(): JsonElement = if (this is JsonNull) JsonObject(emptyMap()) else this
