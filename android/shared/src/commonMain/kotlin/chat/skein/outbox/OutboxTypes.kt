package chat.skein.outbox

import chat.skein.net.WireAttachment
import chat.skein.net.WireReaction
import kotlin.time.Duration

/*
 * The outbox state machine's vocabulary.
 *
 * Nothing in this file may import anything from Android or from an IO library.
 */

/** One durable queue row, as the reducer sees it. */
data class OutboxRow(
    val id: Long,
    val op: String,
    val clientId: String,
    val conversationId: String,
    val payload: String,
    val attempts: Int,
    val createdAt: Long,
)

/**
 * The acknowledgement fields the reducer needs; the full ack is applied by the shell.
 *
 * [attachment] is the `att.upload` half: an upload's response carries an attachment and none of
 * the message fields, a `msg.*` response carries the message fields and — for a media send — an
 * attachment too. Every field but [clientId] is defaulted, so an upload constructs
 * `AckSummary(clientId, attachment = …)` and every existing five-argument construction compiles
 * unchanged and no reducer test moves. `Sender.applyAck` branches on `row.op` before reading
 * any of them, which is what keeps the message defaults from ever being observed on an upload.
 */
data class AckSummary(
    val clientId: String,
    val messageId: String = "",
    val seq: Long = 0,
    val rev: Long = 0,
    val createdAt: Long? = null,
    val attachment: WireAttachment? = null,
    val reactions: List<WireReaction>? = null,
    /**
     * Set by the `MSG_SEND` arm when the payload carried a `scheduled_at`, so the request was
     * a park and its answer a `ScheduleAck` rather than a `MsgAck`.
     *
     * It is on the summary rather than derived from `row.op` because a park's op IS `msg.send`
     * — the one operation on this queue whose acknowledgement is decided by the payload rather
     * than by the column. `Sender.applyAck` reads it first, and `Sender.applyPark` is what it
     * selects: every other field here stays at its default, because a parked row has no
     * `message_id`, no `seq` and no `rev` to carry.
     */
    val parked: Boolean = false,
    /** A send only: the server already had the message, and kept the body it had. */
    val deduped: Boolean = false,
)

/**
 * Per-pass coordination only. The durable queue stays in the `outbox` table; there is no
 * in-memory queue, ever.
 */
data class OutboxState(
    val inFlight: Set<String> = emptySet(),
    /** conversationId → the client_id currently being attempted for that conversation. */
    val heads: Map<String, String> = emptyMap(),
    val passAborted: Boolean = false,
    val consecutiveFailures: Int = 0,
    val draining: Boolean = false,
    val rerunRequested: Boolean = false,
)

sealed interface OutboxEvent {
    data object Wake : OutboxEvent

    data class DueRowsLoaded(val rows: List<OutboxRow>, val now: Long) : OutboxEvent

    data class AttemptSucceeded(val row: OutboxRow, val ack: AckSummary) : OutboxEvent

    data class AttemptRejected(val row: OutboxRow, val reason: String) : OutboxEvent

    /** `now` travels on the event so the reducer stays a pure function of its inputs. */
    data class AttemptFailed(
        val row: OutboxRow,
        val reason: String?,
        val now: Long,
        /** What a `429` asked for. A floor under the backoff, never a replacement for it. */
        val retryAfter: Duration = Duration.ZERO,
    ) : OutboxEvent

    data class Unauthenticated(val row: OutboxRow) : OutboxEvent

    data object NetworkValidated : OutboxEvent

    data object SocketSubscribed : OutboxEvent

    data object Foregrounded : OutboxEvent

    data object ProcessStarted : OutboxEvent

    /** An FCM data message arrived: the process is awake and holding a wakelock anyway. */
    data object PushReceived : OutboxEvent

    data class ManualRetry(val clientId: String) : OutboxEvent

    data class Expired(val clientId: String) : OutboxEvent

    data object Drained : OutboxEvent
}

sealed interface OutboxEffect {
    data object LoadDueRows : OutboxEffect

    data class Attempt(val row: OutboxRow) : OutboxEffect

    data class ApplyAck(val row: OutboxRow, val ack: AckSummary) : OutboxEffect

    /**
     * `clientId` and `conversationId` ride along purely so the effect handler can emit
     * `outbox.failed` with the trace id without a second query on a path that has already
     * failed. They are defaulted so the existing table-driven reducer tests construct it
     * unchanged.
     */
    data class MarkFailed(
        val id: Long,
        val reason: String,
        val clientId: String = "",
        val conversationId: String = "",
        val op: String = "",
    ) : OutboxEffect

    data class Reschedule(val id: Long, val attempts: Int, val at: Long, val reason: String?) : OutboxEffect

    data object ClearBackoff : OutboxEffect

    data object EnsureScheduled : OutboxEffect

    data object CancelScheduled : OutboxEffect

    data object AbortPass : OutboxEffect

    data object ClearSession : OutboxEffect

    data class Requeue(val clientId: String) : OutboxEffect
}

data class Transition(val state: OutboxState, val effects: List<OutboxEffect>)
