package chat.skein.outbox

import kotlin.random.Random

/**
 * A pure `(State, Event) -> (State, Effects)` function with no Android and no IO dependencies.
 *
 * The reducer decides what to do; it never touches the database or the network itself. That is
 * what lets the full state machine — FIFO ordering, at-most-one-attempt-in-flight, abort-pass,
 * backoff scheduling, terminal-vs-transient branching — run headless under JUnit on the JVM in
 * milliseconds.
 */
class OutboxReducer(private val policy: Policy = Backoff.Outbox, private val rng: Random = Random.Default) {
    fun reduce(state: OutboxState, event: OutboxEvent): Transition = when (event) {
        OutboxEvent.NetworkValidated,
        OutboxEvent.SocketSubscribed,
        OutboxEvent.Foregrounded,
        OutboxEvent.ProcessStarted,
        OutboxEvent.PushReceived,
        -> Transition(
            state.copy(passAborted = false, rerunRequested = state.draining),
            listOf(OutboxEffect.ClearBackoff) + if (state.draining) emptyList() else listOf(OutboxEffect.LoadDueRows),
        )

        // Several triggers inside the same second must produce one flush, not concurrent
        // duplicate attempts. A wake arriving while a drain is running sets a "run again" flag
        // rather than starting a second pass.
        OutboxEvent.Wake ->
            if (state.draining) {
                Transition(state.copy(rerunRequested = true), emptyList())
            } else {
                Transition(state.copy(passAborted = false, draining = true), listOf(OutboxEffect.LoadDueRows))
            }

        is OutboxEvent.ManualRetry -> Transition(
            state.copy(passAborted = false),
            listOf(OutboxEffect.Requeue(event.clientId), OutboxEffect.EnsureScheduled, OutboxEffect.LoadDueRows),
        )

        // --- the pass -------------------------------------------------------
        is OutboxEvent.DueRowsLoaded -> {
            if (state.passAborted || event.rows.isEmpty()) {
                Transition(
                    state.copy(draining = false, heads = emptyMap()),
                    if (event.rows.isEmpty()) listOf(OutboxEffect.CancelScheduled) else emptyList(),
                )
            } else {
                // Strict FIFO per conversation, at most one attempt in flight per message: one
                // head per conversation, and conversations flush independently so a stalled
                // one never delays another.
                val heads = event.rows
                    .filter { it.clientId !in state.inFlight }
                    .groupBy { it.conversationId }
                    .mapNotNull { (_, rows) -> rows.minByOrNull { it.id } }
                Transition(
                    state.copy(
                        draining = true,
                        inFlight = state.inFlight + heads.map { it.clientId },
                        heads = heads.associate { it.conversationId to it.clientId },
                    ),
                    heads.map { OutboxEffect.Attempt(it) },
                )
            }
        }

        // --- outcomes -------------------------------------------------------
        is OutboxEvent.AttemptSucceeded -> Transition(
            state.copy(
                inFlight = state.inFlight - event.row.clientId,
                heads = state.heads - event.row.conversationId,
                consecutiveFailures = 0,
                passAborted = false,
            ),
            listOf(OutboxEffect.ApplyAck(event.row, event.ack)),
        )

        // Only a 4xx that cannot succeed on retry marks a row failed. The row stays visible
        // with a failure indicator distinct from the pending indicator and is never silently
        // discarded.
        is OutboxEvent.AttemptRejected -> Transition(
            state.copy(
                inFlight = state.inFlight - event.row.clientId,
                heads = state.heads - event.row.conversationId,
            ),
            listOf(
                OutboxEffect.MarkFailed(
                    event.row.id,
                    event.reason,
                    event.row.clientId,
                    event.row.conversationId,
                    event.row.op,
                ),
            ),
        )

        // No attempt cap for transient failures.
        is OutboxEvent.AttemptFailed -> {
            val attempts = event.row.attempts + 1
            // A server that names a wait is told nothing useful by a request before it is over.
            val at = event.now + maxOf(policy.delayFor(attempts, rng), event.retryAfter).inWholeMilliseconds
            Transition(
                state.copy(
                    inFlight = state.inFlight - event.row.clientId,
                    heads = state.heads - event.row.conversationId,
                    passAborted = true,
                    consecutiveFailures = state.consecutiveFailures + 1,
                ),
                listOf(
                    OutboxEffect.Reschedule(event.row.id, attempts, at, event.reason),
                    OutboxEffect.EnsureScheduled,
                    OutboxEffect.AbortPass,
                ),
            )
        }

        // 401 is neither terminal nor transient: it clears the session and routes to auth. The
        // row is left queued — a revoked device must not lose the user's message.
        is OutboxEvent.Unauthenticated -> Transition(
            state.copy(
                inFlight = state.inFlight - event.row.clientId,
                heads = state.heads - event.row.conversationId,
                passAborted = true,
                draining = false,
            ),
            listOf(OutboxEffect.ClearSession, OutboxEffect.AbortPass),
        )

        is OutboxEvent.Expired -> Transition(state, emptyList())

        OutboxEvent.Drained -> Transition(
            state.copy(draining = false, heads = emptyMap(), passAborted = false, rerunRequested = false),
            if (state.rerunRequested) listOf(OutboxEffect.LoadDueRows) else listOf(OutboxEffect.CancelScheduled),
        )
    }
}
