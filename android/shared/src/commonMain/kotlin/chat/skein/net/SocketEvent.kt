package chat.skein.net

/** The decoded server→client vocabulary. Anything outside it never reaches the store. */
sealed interface SocketEvent {
    data class MsgNew(val conversationId: String, val message: WireMessage) : SocketEvent

    data class MsgEdit(
        val conversationId: String,
        val messageId: String,
        val seq: Long,
        val rev: Long,
        val editedAt: String?,
        val body: String?,
    ) : SocketEvent

    data class MsgDelete(val conversationId: String, val messageId: String, val seq: Long, val rev: Long, val deletedAt: String?) :
        SocketEvent

    data class ReadUpdate(val conversationId: String, val userId: String, val seq: Long, val at: String?) : SocketEvent

    data class DeliveredUpdate(val conversationId: String, val userId: String, val seq: Long, val at: String?) : SocketEvent

    /**
     * The group tick aggregate:
     * `{"v":1,"t":"ticks.update","cid":"91","d":{"read_seq":412,"delivered_seq":447}}`,
     * broadcast on the private-user channels, both integers always present.
     *
     * One frame per advance carrying the MIN over current participants, instead of a
     * `read.update` / `delivered.update` per member per advance — ~1,500 frames per message at
     * N = 500 rather than ~500,000. It carries no `user_id` because it is not any one
     * participant's watermark; it is an aggregate, and the two integers land on the
     * conversation row rather than on a participant row.
     */
    data class TicksUpdate(val conversationId: String, val readSeq: Long, val deliveredSeq: Long) : SocketEvent

    data class ConvChanged(val conversationId: String) : SocketEvent

    /**
     * A message's reactions changed. Best-effort: never queued for an offline device, never
     * retried, never acknowledged — losing one corrupts nothing, because the react already
     * advanced the message's `rev` and the ordinary delta redelivers the row with its list.
     *
     * [reactions] is the complete list, not a delta, so applying it is a wholesale replace.
     * [rev] is the *message's* new revision, which is what the staleness guard in
     * `EventApplier` compares against — there is no per-reaction revision anywhere.
     */
    data class ReactionUpdate(val conversationId: String, val messageId: String, val rev: Long, val reactions: List<WireReaction>) :
        SocketEvent

    /**
     * The whole tally after a vote or a close, carrying the message's new `rev` —
     * [ReactionUpdate]'s shape and for its reason: whole state, never a delta, so the client
     * needs only the `rev` guard it already applies and no ordering rule between frames.
     */
    data class PollUpdate(val conversationId: String, val messageId: String, val rev: Long, val poll: WirePoll) : SocketEvent

    /**
     * The pin state after a pin or unpin, whole and rev-carried. [pin] null IS the unpin — the
     * frame always carries the key, unlike the message row where absence is the resting state.
     */
    data class PinUpdate(val conversationId: String, val messageId: String, val rev: Long, val pin: WirePin?) : SocketEvent

    /** Ephemeral — never persisted anywhere. */
    data class Typing(val conversationId: String, val userId: String, val on: Boolean) : SocketEvent

    data class ConnClose(val reason: String?) : SocketEvent

    data class CallOffer(
        val conversationId: String,
        val callId: Long,
        val callerUserId: String,
        val callerName: String,
        val sdp: String,
        /** `voice` or `video`: the ring surface renders it before any SDP is applied. */
        val kind: String,
    ) : SocketEvent

    data class CallAnswer(val conversationId: String, val callId: Long, val sdp: String, val answeredBy: String) : SocketEvent

    data class CallIce(val conversationId: String, val callId: Long, val candidate: String, val fromUserId: String) : SocketEvent

    data class CallEnd(val conversationId: String, val callId: Long, val reason: String) : SocketEvent
}

enum class SocketState { Disconnected, Connecting, Authenticating, Subscribed }
