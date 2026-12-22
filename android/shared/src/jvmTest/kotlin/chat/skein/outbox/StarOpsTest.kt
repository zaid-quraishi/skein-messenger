package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.StarRepository
import chat.skein.net.OpType
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `msg.star` op end to end, headless, against a real [AppContainer], a real SQLite, a real
 * `Sender` and a real `SkeinApi` over a mock engine.
 */
class StarOpsTest {

    // --- the fake server ---------------------------------------------------

    /**
     * Behaves like the real routes in the respects the client depends on: two verbs on one
     * path, never a toggle, both answering `204` with no body at all — a star allocates no
     * `rev`, moves no `seq` and produces no frame, so there is nothing for a body to carry.
     */
    private class Server {
        /** `method to messageId` for every star request that reached the wire, in order. */
        val calls = mutableListOf<Pair<HttpMethod, String>>()

        /** Every path requested, including ones this endpoint does not serve. */
        val paths = mutableListOf<String>()

        /** Set to fail the next star request with this status. */
        var failure: HttpStatusCode? = null

        /**
         * Runs inside the handler, while the attempt that triggered it is still in the air —
         * the only place an in-flight race can be arranged.
         */
        var whileInFlight: (suspend () -> Unit)? = null
    }

    private fun TestPlatform.serve(server: Server) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            if (!path.endsWith("/star")) {
                respondError(HttpStatusCode.NotImplemented)
            } else {
                server.calls += request.method to path.removeSuffix("/star").substringAfterLast('/')
                server.whileInFlight?.invoke()
                val failure = server.failure
                if (failure != null) {
                    server.failure = null
                    respondError(failure)
                } else {
                    respond("", HttpStatusCode.NoContent)
                }
            }
        }
    }

    // --- fixtures ----------------------------------------------------------

    private suspend fun signedIn(server: Server = Server()): Triple<TestPlatform, AppContainer, Server> {
        val platform = TestPlatform()
        platform.serve(server)
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = ME, deviceId = "d1")
        return Triple(platform, container, server)
    }

    /** How many times a successful compose asked for a drain. See the class header. */
    private var wakes = 0

    private fun AppContainer.quiet(platform: TestPlatform): StarRepository =
        StarRepository(db, write, api, platform.clock, platform.outboxScheduler) { wakes += 1 }

    /**
     * An acknowledged server message: `local_id == server_id`, so it can be named on the wire.
     */
    private suspend fun AppContainer.seed(id: String = MSG, cid: String = CID, seq: Long = 1) {
        messages.applyServerMessages(
            cid,
            listOf(
                chat.skein.net.WireMessage(
                    id = id,
                    senderId = "peer",
                    seq = seq,
                    rev = seq,
                    type = "text",
                    body = "hi",
                    createdAt = "2026-08-09T10:00:00.000Z",
                ),
            ),
        )
    }

    private fun AppContainer.starRow(localId: String = MSG) =
        db.outboxQueries.byClientIdAndOp(localId, OpType.MSG_STAR).executeAsOneOrNull()

    private fun AppContainer.marked(localId: String = MSG) = db.starredQueries.isStarred(localId).executeAsOne()

    // --- coalescing --------------------------------------------------------

    /**
     * The headline property: star then unstar while offline is one row carrying the last
     * intent, and the intermediate state never leaves the device.
     *
     * The coalescing key is the message's `client_id`, so `outbox_client_op UNIQUE (client_id,
     * op)` does the whole of it — the queue gains no statement and the reducer gains no case.
     * Without it a user changing their mind produces two requests whose relative order the
     * network decides, and the mark the server ends up holding is whichever arrived last.
     */
    @Test
    fun `a star followed by an unstar transmits only the unstar`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        quiet.star(MSG, starred = true)
        assertTrue(c.marked(), "the marker is optimistic — it is there in the frame the user tapped it")
        quiet.star(MSG, starred = false)

        assertEquals(1L, c.db.outboxQueries.queuedCount().executeAsOne(), "one row per message, held by the UNIQUE index")
        assertEquals("""{"starred":false}""", assertNotNull(c.starRow()).payload, "the latest desired state wins")
        assertFalse(c.marked(), "and the optimistic marker went with it")

        c.sender.drainOnce()

        assertEquals(listOf(HttpMethod.Delete to MSG), server.calls, "exactly one request, and it is the clear")
        assertNull(c.starRow(), "the row is consumed by its ack")
    }

    @Test
    fun `a re-star coalesces in place, keeping its id, its backoff and its expiry window`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        quiet.star(MSG, starred = true)
        platform.handler = { throw java.io.IOException("dead radio") }
        c.sender.drainOnce()
        val first = assertNotNull(c.starRow())
        assertEquals(1L, first.attempts, "the failed attempt is what puts a schedule on the row")
        assertTrue(first.next_attempt_at > 0)

        platform.serve(server)
        quiet.star(MSG, starred = false)
        quiet.star(MSG, starred = true)

        val row = assertNotNull(c.starRow())
        assertEquals(first.id, row.id, "DO UPDATE, never delete-and-reinsert: the id IS the FIFO position")
        assertEquals("""{"starred":true}""", row.payload)
        assertEquals(first.attempts, row.attempts, "a gesture is not a retry and must not reset the backoff")
        assertEquals(first.next_attempt_at, row.next_attempt_at, "nor is it evidence the network came back")
        assertEquals(first.created_at, row.created_at, "the 24-hour window still runs from the first gesture")
    }

    /**
     * The ordinary case, stated because "the row survives a superseding payload" is only
     * correct behaviour if the matching ack still consumes it.
     */
    @Test
    fun `an ack consumes the row and the mark stands`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quiet(platform).star(MSG, starred = true)

        c.sender.drainOnce()

        assertEquals(listOf(HttpMethod.Put to MSG), server.calls)
        assertNull(c.starRow(), "a 204 with no body: consuming the row is the whole acknowledgement")
        assertTrue(c.marked(), "and the mark the user made is still there")
    }

    // --- one transaction ---------------------------------------------------

    /**
     * The marker and the queue row are one commit, and the commit precedes every byte.
     *
     * Two transactions would admit a rendered marker with no queue entry — a star that looks
     * applied and never will be — or a queue entry with no marker. "No network attempt
     * precedes the commit" is asserted from INSIDE the handler rather than by counting
     * afterwards, which makes it race-free by construction: the check runs whenever a request
     * happens, so a request that overtook the commit would be caught however the dispatchers
     * were scheduled.
     */
    @Test
    fun `the marker and the queue row commit together, before any byte is transmitted`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        var sawUncommitted = false
        server.whileInFlight = {
            val committed = c.write.write {
                c.db.starredQueries.isStarred(MSG).executeAsOne() &&
                    c.db.outboxQueries.byClientIdAndOp(MSG, OpType.MSG_STAR).executeAsOneOrNull() != null
            }
            if (!committed) sawUncommitted = true
        }

        val queued = c.quiet(platform).star(MSG, starred = true)

        assertTrue(queued)
        assertTrue(c.marked(), "the marker is durable at the same instant the queue entry is")
        assertNotNull(c.starRow())
        assertEquals(1, wakes, "the wake comes AFTER the commit, never before it")
        assertTrue(platform.outboxScheduler.scheduled, "and the reboot-survival schedule with it")

        c.sender.drainOnce()
        assertFalse(sawUncommitted, "no request may observe a queue row whose marker has not committed")
    }

    /**
     * The refusal leaves the store exactly as it found it, which is the other face of "one
     * transaction": there is no partial write to observe because there is no second write.
     *
     * A message with no `server_id` cannot be named on the wire, so there is nothing for the
     * payload to resolve to at attempt time. `menuable()` hides the affordance for exactly
     * this case; this is the belt behind it, and a belt that left a marker behind would be
     * worse than none.
     */
    @Test
    fun `a star against a message with no server id writes nothing and makes no request`() = runTest {
        val (platform, c, server) = signedIn()
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPending(PENDING, CID, ME, null, "not yet acked", 1_000)
        }

        val queued = c.quiet(platform).star(PENDING, starred = true)

        assertFalse(queued, "the refusal is reported, not swallowed")
        assertFalse(c.marked(PENDING), "no optimistic marker on a message the wire has no name for")
        assertNull(c.starRow(PENDING))
        assertEquals(0, wakes, "a refusal wakes nothing")
        assertEquals(emptyList(), server.paths)
    }

    /** A tombstone has nothing left to keep, so there is nothing to enqueue. */
    @Test
    fun `a star against a tombstone writes nothing and makes no request`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.write.write { c.db.messageQueries.applyDelete(9_999, 5, MSG) }

        val queued = c.quiet(platform).star(MSG, starred = true)

        assertFalse(queued)
        assertFalse(c.marked())
        assertNull(c.starRow())
        assertEquals(emptyList(), server.paths)
    }

    // --- the terminal path -------------------------------------------------

    /**
     * A permanently failed star leaves the local row reconciled rather than stranded.
     *
     * Every terminal outcome of `PUT /messages/{id}/star` is a `404` from a statement gated on
     * participation — no such message, a conversation the user is not in or has left, a
     * tombstone — and every one of them means the server holds no mark for this user on that
     * message. So "delete my row" is correct in all of them with no case analysis.
     */
    @Test
    fun `a terminal refusal parks the row and reconciles the optimistic marker away`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quiet(platform).star(MSG, starred = true)
        assertTrue(c.marked(), "the marker is there to be reconciled")
        server.failure = HttpStatusCode.NotFound

        c.sender.drainOnce()

        assertEquals("failed", assertNotNull(c.starRow()).state)
        assertFalse(c.marked(), "the mark must not outlive the op that was supposed to make it true")
    }

    /**
     * The other direction of the same handler, and it is a no-op by construction: a terminal
     * refusal of an *unstar* is unreachable from a correct client — the route answers `204`
     * for a message that was never starred and for one that does not exist alike — and if it
     * happened anyway the local row is already absent, so the reconciliation matches zero
     * rows.
     *
     * Asserted because a handler that ran the opposite statement, or that branched on the
     * payload, would look identical in the test above.
     */
    @Test
    fun `a terminal refusal of an unstar leaves an unrelated message's mark alone`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed(id = MSG)
        c.seed(id = OTHER, seq = 2)
        val quiet = c.quiet(platform)

        // Both marked and both acknowledged first, so what follows is the refusal and nothing
        // else. Drained one at a time because `dueHeads` is strict FIFO *per conversation* and
        // these two share one.
        quiet.star(MSG, starred = true)
        c.sender.drainOnce()
        quiet.star(OTHER, starred = true)
        c.sender.drainOnce()
        assertTrue(c.marked(MSG) && c.marked(OTHER))

        quiet.star(MSG, starred = false)
        server.failure = HttpStatusCode.NotFound
        c.sender.drainOnce()

        assertEquals("failed", assertNotNull(c.starRow(MSG)).state)
        assertFalse(c.marked(MSG), "the optimistic clear stands and the reconciliation is a no-op on top of it")
        assertTrue(c.marked(OTHER), "a message the failure did not name is untouched")
    }

    /**
     * A transient status is not terminal, so neither the row nor the mark is touched: a star
     * composed against a flaky network still delivers.
     */
    @Test
    fun `a transient failure keeps the row queued and leaves the mark alone`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quiet(platform).star(MSG, starred = true)
        server.failure = HttpStatusCode.ServiceUnavailable

        c.sender.drainOnce()

        val row = assertNotNull(c.starRow())
        assertEquals("queued", row.state, "5xx is transient")
        assertEquals(1L, row.attempts)
        assertTrue(c.marked(), "and the user's mark stays put while it retries")
    }

    /**
     * FIFO is per conversation, so a star behind a backoff in one conversation delays only
     * what is behind it there. Asserted on `dueHeads`' SQL, where the property lives, with
     * rows written straight to the queue so no `Sender` is constructed and no background drain
     * can consume them between the arrangement and the assertion.
     */
    @Test
    fun `a star in one conversation does not delay another conversation's queue`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.outboxQueries.enqueue(OpType.MSG_STAR, "m-1", CID, """{"starred":true}""", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "behind", CID, "{}", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "elsewhere", "conv2", "{}", 0, 0)
        }

        val heads = c.outbox.dueHeads()

        assertEquals(
            listOf("m-1" to OpType.MSG_STAR, "elsewhere" to OpType.MSG_SEND),
            heads.map { it.clientId to it.op },
            "conv1 offers only its star; conv2 flushes independently",
        )
        assertTrue(heads.none { it.clientId == "behind" }, "a later message in the SAME conversation waits, as it must")
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val MSG = "srv-1"
        const val OTHER = "srv-2"
        const val PENDING = "client-pending"
    }
}
