package chat.skein.outbox

import kotlin.math.pow
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The reducer is pure and has no Android or IO dependency, so the whole state machine runs
 * headless in milliseconds.
 */
class OutboxReducerTest {

    private val reducer = OutboxReducer(rng = Random(1))

    private fun row(id: Long, cid: String, attempts: Int = 0) = OutboxRow(id, "msg.send", "c$id", cid, "{}", attempts, 0)

    @Test
    fun `wake while draining requests a rerun rather than a second pass`() {
        val draining = OutboxState(draining = true)
        val (state, effects) = reducer.reduce(draining, OutboxEvent.Wake)
        assertTrue(state.rerunRequested)
        assertTrue(effects.isEmpty(), "a second concurrent pass must not be started")
    }

    @Test
    fun `strict FIFO picks the oldest row per conversation and no more`() {
        val rows = listOf(row(3, "b"), row(1, "a"), row(2, "a"), row(4, "b"))
        val (state, effects) = reducer.reduce(OutboxState(draining = true), OutboxEvent.DueRowsLoaded(rows, 0))
        val attempted = effects.filterIsInstance<OutboxEffect.Attempt>().map { it.row.id }.sorted()
        assertEquals(listOf(1L, 3L), attempted, "one head per conversation, oldest first")
        assertEquals(2, state.inFlight.size)
    }

    @Test
    fun `conversations flush independently`() {
        val rows = listOf(row(1, "a"), row(9, "b"))
        val (_, effects) = reducer.reduce(OutboxState(draining = true), OutboxEvent.DueRowsLoaded(rows, 0))
        assertEquals(2, effects.filterIsInstance<OutboxEffect.Attempt>().size)
    }

    @Test
    fun `a transient failure reschedules with backoff and aborts the pass`() {
        val r = row(1, "a", attempts = 2)
        val start = OutboxState(inFlight = setOf(r.clientId), heads = mapOf("a" to r.clientId))
        val (state, effects) = reducer.reduce(start, OutboxEvent.AttemptFailed(r, "timeout", now = 1_000))
        val reschedule = effects.filterIsInstance<OutboxEffect.Reschedule>().single()
        assertEquals(3, reschedule.attempts, "attempts increments; there is no cap")
        assertTrue(reschedule.at >= 1_000, "the next attempt is in the future")
        assertTrue(reschedule.at <= 1_000 + 4.seconds.inWholeMilliseconds, "full jitter stays under the ceiling")
        assertTrue(state.passAborted, "one failed attempt is enough evidence the network is the problem")
        assertTrue(effects.any { it is OutboxEffect.AbortPass })
        assertTrue(effects.none { it is OutboxEffect.MarkFailed }, "a transient failure never marks a row failed")
    }

    @Test
    fun `a wait the server asked for is the shortest wait`() {
        val (_, effects) = reducer.reduce(
            OutboxState(),
            OutboxEvent.AttemptFailed(row(1, "a"), "rate_limited", now = 1_000, retryAfter = 40.seconds),
        )
        assertEquals(41_000, effects.filterIsInstance<OutboxEffect.Reschedule>().single().at)
    }

    @Test
    fun `only a terminal rejection marks the row failed`() {
        val r = row(1, "a")
        val (_, effects) = reducer.reduce(OutboxState(), OutboxEvent.AttemptRejected(r, "validation_failed"))
        assertEquals("validation_failed", effects.filterIsInstance<OutboxEffect.MarkFailed>().single().reason)
    }

    @Test
    fun `401 clears the session and does not fail the row`() {
        val r = row(1, "a")
        val (_, effects) = reducer.reduce(OutboxState(), OutboxEvent.Unauthenticated(r))
        assertTrue(effects.any { it is OutboxEffect.ClearSession })
        assertTrue(effects.none { it is OutboxEffect.MarkFailed }, "a revoked device must not lose the user's message")
        assertTrue(effects.none { it is OutboxEffect.Reschedule })
    }

    @Test
    fun `an immediate-retry trigger clears the delay but never the attempt counter`() {
        val (_, effects) = reducer.reduce(OutboxState(), OutboxEvent.NetworkValidated)
        assertTrue(effects.any { it is OutboxEffect.ClearBackoff })
        // Nothing in the effect set resets `attempts`: a network that reappears and
        // immediately fails again must not restart at a 1 s ceiling.
        assertTrue(effects.none { it is OutboxEffect.Reschedule })
    }

    @Test
    fun `an empty due set ends the pass and cancels the scheduled work`() {
        val (state, effects) = reducer.reduce(OutboxState(draining = true), OutboxEvent.DueRowsLoaded(emptyList(), 0))
        assertTrue(!state.draining)
        assertTrue(effects.any { it is OutboxEffect.CancelScheduled })
    }

    @Test
    fun `a success applies the ack and clears the in-flight marker`() {
        val r = row(1, "a")
        val start = OutboxState(inFlight = setOf(r.clientId), heads = mapOf("a" to r.clientId), consecutiveFailures = 3)
        val ack = AckSummary(r.clientId, "m1", seq = 7, rev = 9, createdAt = 123)
        val (state, effects) = reducer.reduce(start, OutboxEvent.AttemptSucceeded(r, ack))
        assertEquals(ack, effects.filterIsInstance<OutboxEffect.ApplyAck>().single().ack)
        assertTrue(state.inFlight.isEmpty())
        assertEquals(0, state.consecutiveFailures)
    }

    /**
     * An ack for a `client_id` the reducer never tracked as in-flight — e.g. a duplicate HTTP
     * response replayed by a proxy, or a stray second `AttemptSucceeded` for a row some other
     * code path already resolved. The reducer cannot know whether a local row still exists for
     * it (only the DB does, in `Sender.applyAck`'s `existing != null` guard) — its job is only
     * to stay total and still delegate via `ApplyAck` rather than throwing or corrupting
     * bookkeeping for unrelated conversations.
     */
    @Test
    fun `an ack for an unknown client_id is safe and still delegates via ApplyAck`() {
        val stray = row(99, "z")
        val start = OutboxState(inFlight = setOf("someone-else"), heads = mapOf("a" to "someone-else"))
        val ack = AckSummary(stray.clientId, "m-stray", seq = 1, rev = 1, createdAt = null)
        val (state, effects) = reducer.reduce(start, OutboxEvent.AttemptSucceeded(stray, ack))

        assertEquals(ack, effects.filterIsInstance<OutboxEffect.ApplyAck>().single().ack, "the shell decides no-op, not the reducer")
        assertEquals(setOf("someone-else"), state.inFlight, "removing an absent key must not disturb the real in-flight row")
        assertEquals(mapOf("a" to "someone-else"), state.heads, "nor the unrelated conversation's head")
    }

    /**
     * The same ack delivered twice — a duplicate HTTP response, or a socket echo of a message
     * whose ack already landed over REST. Reducing it a second time must be exactly as safe as
     * the first: no exception from subtracting an already-absent key, and the same `ApplyAck`
     * effect both times (idempotency lives in the DB's `upsertFromServer` UPSERT and
     * `deleteById`, not here — the reducer's job is only to not crash and to keep asking for
     * the same effect).
     */
    @Test
    fun `the same ack applied twice is idempotent at the reducer level`() {
        val r = row(1, "a")
        val start = OutboxState(inFlight = setOf(r.clientId), heads = mapOf("a" to r.clientId))
        val ack = AckSummary(r.clientId, "m1", seq = 7, rev = 9, createdAt = 123)

        val (afterFirst, firstEffects) = reducer.reduce(start, OutboxEvent.AttemptSucceeded(r, ack))
        val (afterSecond, secondEffects) = reducer.reduce(afterFirst, OutboxEvent.AttemptSucceeded(r, ack))

        assertEquals(ack, firstEffects.filterIsInstance<OutboxEffect.ApplyAck>().single().ack)
        assertEquals(ack, secondEffects.filterIsInstance<OutboxEffect.ApplyAck>().single().ack)
        assertTrue(afterSecond.inFlight.isEmpty(), "still empty, not a crash from removing an already-absent client_id")
        assertEquals(afterFirst, afterSecond, "reducing the duplicate changes nothing further")
    }

    @Test
    fun `a send rejected as already existing is terminal, not transient`() {
        val r = row(1, "a")
        val (_, effects) = reducer.reduce(OutboxState(), OutboxEvent.AttemptRejected(r, "already_exists"))
        val failed = effects.filterIsInstance<OutboxEffect.MarkFailed>().single()
        assertEquals("already_exists", failed.reason)
        assertEquals(r.id, failed.id)
        assertTrue(effects.none { it is OutboxEffect.Reschedule }, "already-exists must never be treated as retryable")
    }
}

class BackoffTest {

    @Test
    fun `full jitter never exceeds the exponential ceiling`() {
        val policy = Backoff.Outbox
        val rng = Random(42)
        repeat(200) {
            for (attempt in 1..10) {
                val ceiling = minOf(policy.cap, policy.base * policy.factor.pow(attempt - 1))
                val delay = policy.delayFor(attempt, rng)
                assertTrue(delay <= ceiling, "attempt $attempt produced $delay above $ceiling")
                assertTrue(delay >= kotlin.time.Duration.ZERO)
            }
        }
    }

    @Test
    fun `the ceiling is capped at 60 seconds`() {
        val rng = Random(7)
        repeat(100) { assertTrue(Backoff.Outbox.delayFor(30, rng) <= 60.seconds) }
    }

    @Test
    fun `the socket ceiling is capped at 30 seconds`() {
        val rng = Random(7)
        repeat(100) { assertTrue(Backoff.Socket.delayFor(30, rng) <= 30.seconds) }
    }

    /**
     * Bounds and the cap are covered above; this is the missing third leg — proving the "full"
     * in full jitter is real. A regression that accidentally made `delayFor` deterministic
     * (e.g. dropping the `rng.nextDouble()` multiply) would pass every bounds/cap assertion
     * above while silently reintroducing the exact thundering-herd failure mode full jitter
     * exists to prevent.
     */
    @Test
    fun `full jitter actually varies between draws, not just in theory`() {
        val rng = Random(2024)
        val draws = List(50) { Backoff.Outbox.delayFor(attempt = 5, rng) }
        assertTrue(draws.toSet().size > 1, "identical output on every draw means jitter is not actually random")
    }

    @Test
    fun `two independently seeded runs of the same policy do not coincide`() {
        val a = List(20) { i -> Backoff.Outbox.delayFor(attempt = 4, Random(i)) }
        val b = List(20) { i -> Backoff.Outbox.delayFor(attempt = 4, Random(i + 10_000)) }
        assertTrue(a != b, "two runs seeded differently must not produce the same sequence")
    }

    @Test
    fun `reconnect backoff is full jitter bounded to 0 to 30 seconds and actually varies`() {
        val rng = Random(123)
        repeat(300) {
            val delay = Backoff.Socket.delayFor(attempt = 12, rng)
            assertTrue(delay >= kotlin.time.Duration.ZERO, "full jitter's floor is zero, not the ceiling")
            assertTrue(delay <= 30.seconds, "the socket ceiling is 30s regardless of attempt count")
        }
        val draws = List(50) { Backoff.Socket.delayFor(attempt = 6, rng) }
        assertTrue(draws.toSet().size > 1, "reconnect jitter must vary too, or N devices reconnect in lockstep after a deploy")
    }
}
