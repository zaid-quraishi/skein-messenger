package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.Envelope
import chat.skein.net.ErrorCode
import chat.skein.net.MsgReactResult
import chat.skein.net.OpType
import chat.skein.net.ReactPayload
import chat.skein.net.SkeinJson
import chat.skein.net.WireMessage
import chat.skein.net.WireReaction
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `msg.react` op end to end, headless, against a real [AppContainer], a real SQLite, a real
 * `Sender` and a real `SkeinApi` over a mock engine.
 */
class ReactionOutboxTest {

    // --- the fake server ---------------------------------------------------

    /**
     * Behaves like the real endpoint in the respects the client depends on: two routes rather
     * than one toggle, and both answering the same three keys — the message id, a fresh `rev`,
     * and the complete reaction list.
     */
    private class Server {
        val paths = mutableListOf<String>()

        /**
         * `messageId to emoji` for every `PUT`, in order — a set that reached the wire. The
         * emoji is recorded as the empty string when the payload carried none, so a `PUT` that
         * lost its emoji fails an assertion here rather than reading as a clear.
         */
        val sets = mutableListOf<Pair<String, String>>()

        /** `messageId` for every `DELETE`, in order. A clear that reached the wire. */
        val clears = mutableListOf<String>()

        /** What the server holds, keyed by message id — the authoritative list it answers with. */
        val held = mutableMapOf<String, MutableMap<String, String>>()

        var rev = 100L

        /** Set to fail the next reaction request with this status and [errorCode]. */
        var failure: HttpStatusCode? = null
        var errorCode: String = ErrorCode.MESSAGE_GONE.wire

        /**
         * Runs inside the handler, i.e. while the attempt that triggered it is still in the
         * air. That is the only place the in-flight payload race can be arranged.
         */
        var whileInFlight: (suspend () -> Unit)? = null

        fun apply(messageId: String, user: String, emoji: String?): List<WireReaction> {
            val rows = held.getOrPut(messageId) { mutableMapOf() }
            if (emoji == null) rows.remove(user) else rows[user] = emoji
            return rows.map { WireReaction(it.key, it.value) }
        }
    }

    private fun TestPlatform.serve(server: Server, me: String = ME) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            if (!path.endsWith("/reaction")) {
                respondError(HttpStatusCode.NotImplemented)
            } else {
                val messageId = path.removeSuffix("/reaction").substringAfterLast('/')
                // The verb IS the operation: `DELETE` can carry no emoji, so a clear is
                // unreachable from a malformed set and vice versa.
                val emoji = if (request.method == HttpMethod.Delete) {
                    server.clears += messageId
                    null
                } else {
                    val body = (request.body as? TextContent)?.text.orEmpty()
                    val envelope = SkeinJson.decodeFromString(Envelope.serializer(), body)
                    SkeinJson.decodeFromJsonElement(ReactPayload.serializer(), envelope.d).emoji
                        .also { server.sets += messageId to it.orEmpty() }
                }

                server.whileInFlight?.invoke()

                val failure = server.failure
                if (failure != null) {
                    server.failure = null
                    respond(
                        """{"error":{"code":"${server.errorCode}","message":"gone"}}""",
                        failure,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                } else {
                    val reactions = server.apply(messageId, me, emoji)
                    respond(
                        SkeinJson.encodeToString(
                            Envelope.serializer(),
                            Envelope.of(
                                OpType.MSG_REACT,
                                d = SkeinJson.encodeToJsonElement(
                                    MsgReactResult.serializer(),
                                    MsgReactResult(messageId = messageId, rev = ++server.rev, reactions = reactions),
                                ),
                            ),
                        ),
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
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

    /**
     * The container's own [MessageRepository] with its wake recorded rather than performed —
     * the same `db`, `write`, `session`, clock and scheduler, so every statement it issues is
     * the production one.
     */
    private fun AppContainer.quiet(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { wakes += 1 }

    /**
     * An acknowledged server message: `local_id == server_id`, so it can be named on the wire.
     */
    private suspend fun AppContainer.seed(id: String = MSG, cid: String = CID, seq: Long = 1) {
        messages.applyServerMessages(
            cid,
            listOf(
                WireMessage(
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

    private fun AppContainer.reactRow(localId: String = MSG) =
        db.outboxQueries.byClientIdAndOp(localId, OpType.MSG_REACT).executeAsOneOrNull()

    private fun AppContainer.chips(localId: String = MSG) = db.reactionQueries.forMessage(localId).executeAsList()

    /** One row, the latest desired state, in the original position, on the original schedule. */
    @Test
    fun `three reacts coalesce into one row carrying the third, keeping its id and its backoff`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        quiet.react(MSG, "👍")
        // One transient failure, so `attempts` and `next_attempt_at` are worth asserting on.
        platform.handler = { throw java.io.IOException("dead radio") }
        c.sender.drainOnce()
        val first = assertNotNull(c.reactRow())
        assertEquals(1L, first.attempts, "the failed attempt is what puts a schedule on the row")
        assertTrue(first.next_attempt_at > 0)

        platform.serve(server)
        quiet.react(MSG, "❤️")
        quiet.react(MSG, "😂")

        assertEquals(1L, c.db.outboxQueries.queuedCount().executeAsOne(), "one row per message, held by the UNIQUE index")
        val row = assertNotNull(c.reactRow())
        assertEquals(first.id, row.id, "DO UPDATE, never delete-and-reinsert: the id IS the FIFO position")
        assertEquals("""{"emoji":"😂"}""", row.payload, "the latest desired state wins")
        assertEquals(first.attempts, row.attempts, "a tap is not a retry and must not reset the backoff")
        assertEquals(first.next_attempt_at, row.next_attempt_at, "nor is it evidence the network came back")
        assertEquals(first.created_at, row.created_at, "the 24-hour window still runs from the first tap")
    }

    /**
     * The chip follows the same rule the queue does, because they are written in the same
     * transaction: one row per user, replaced rather than accumulated.
     */
    @Test
    fun `three reacts leave one chip carrying the third emoji`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        quiet.react(MSG, "👍")
        quiet.react(MSG, "❤️")
        quiet.react(MSG, "😂")

        val chips = c.chips()
        assertEquals(1, chips.size, "one per user, held by the primary key rather than by agreement")
        assertEquals("😂", chips.single().emoji)
        assertEquals(3, wakes, "every accepted tap asks for a drain")
    }

    /**
     * A set the user changed their mind about never reaches anyone. The clear is not a second
     * operation queued behind the set — it REPLACES it, so the intermediate state is not
     * merely invisible on this device, it is never transmitted at all.
     */
    @Test
    fun `a set followed by a clear transmits only the clear`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        quiet.react(MSG, "👍")
        quiet.react(MSG, null)
        assertEquals("{}", assertNotNull(c.reactRow()).payload, "absent means clear — the one place an omission is meaningful")
        assertTrue(c.chips().isEmpty(), "and the optimistic chip went with it")

        c.sender.drainOnce()

        assertEquals(emptyList(), server.sets, "no set may ever reach the wire")
        assertEquals(listOf(MSG), server.clears, "exactly one request, and it is the clear")
        assertNull(c.reactRow(), "the row is consumed by its ack")
    }

    /**
     * FIFO is per conversation, so a react parked behind a backoff in one conversation delays
     * only what is behind it there. Asserted on `dueHeads`' SQL, where the property lives,
     * with rows written straight to the queue so no `Sender` is constructed and no background
     * drain can consume them between the arrangement and the assertion.
     */
    @Test
    fun `a react in one conversation does not delay another conversation's queue`() = runTest {
        val c = AppContainer(TestPlatform())
        c.write.write {
            c.db.outboxQueries.enqueue(OpType.MSG_REACT, "m-1", CID, """{"emoji":"👍"}""", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "behind", CID, "{}", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "elsewhere", "conv2", "{}", 0, 0)
        }

        val heads = c.outbox.dueHeads()

        assertEquals(
            listOf("m-1" to OpType.MSG_REACT, "elsewhere" to OpType.MSG_SEND),
            heads.map { it.clientId to it.op },
            "conv1 offers only its react; conv2 flushes independently",
        )
        assertTrue(heads.none { it.clientId == "behind" }, "a later message in the SAME conversation waits, as it must")
    }

    /**
     * A re-react against a row this device has already PARKED is a NEW user intent, not a
     * retry of the old one: the coalescing rule is "latest desired state per message wins",
     * and a desired state that can never drain is not winning. Un-parking must not become a
     * backoff reset, or the tap-storm hot loop comes back through the side door.
     */
    @Test
    fun `a re-react un-parks a failed row without resetting its backoff`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)
        quiet.react(MSG, "👍")
        server.failure = HttpStatusCode.Gone
        c.sender.drainOnce()

        val parked = assertNotNull(c.reactRow())
        assertEquals("failed", parked.state)
        assertTrue(c.chips().isEmpty(), "the terminal refusal took the chip with it")

        quiet.react(MSG, "🙏")

        val row = assertNotNull(c.reactRow())
        assertEquals("queued", row.state, "a new tap is a new intent, and a parked row can never drain")
        assertEquals("""{"emoji":"🙏"}""", row.payload)
        assertEquals(parked.id, row.id)
        assertEquals(parked.attempts, row.attempts, "un-parking is not a backoff reset")
        assertEquals(parked.next_attempt_at, row.next_attempt_at)
    }

    @Test
    fun `an ack for a superseded payload leaves the rewritten row, and it drains again`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)
        quiet.react(MSG, "👍")
        val before = assertNotNull(c.reactRow())

        // The row as it stood when the SECOND attempt reached the wire — read from inside the
        // handler, which is what makes "the first ack did not consume it" an observation
        // rather than a race with the drain loop's next iteration.
        var atSecondAttempt: chat.skein.db.Outbox? = null
        var requests = 0
        server.whileInFlight = {
            when (++requests) {
                // The user taps again in the window between the request leaving the device and
                // the response arriving. Written with the statement `react` itself uses rather
                // than through `react`, whose wake would start a second drain on a real
                // dispatcher and race everything below.
                1 -> c.write.write {
                    c.db.outboxQueries.enqueueOrReplace(OpType.MSG_REACT, MSG, CID, """{"emoji":"😂"}""", 0L, 0L)
                }

                2 -> atSecondAttempt = c.write.write { c.reactRow() }
            }
        }

        c.sender.drainOnce()

        val survivor = assertNotNull(atSecondAttempt, "an ack for a payload that has since moved must delete nothing")
        assertEquals(before.id, survivor.id, "the same row, still in the same position — the id IS the FIFO slot")
        assertEquals("""{"emoji":"😂"}""", survivor.payload, "carrying the tap the first ack would have discarded")
        assertEquals(
            listOf(MSG to "👍", MSG to "😂"),
            server.sets,
            "the survivor drains again carrying the newer state; with a delete-by-id the second tap never leaves the device",
        )
        assertNull(c.reactRow(), "and the ack matching its own payload finally consumes it")
        assertEquals(mapOf(ME to "😂"), server.held.getValue(MSG), "the server ends holding the user's last tap")
        assertEquals(listOf(ME to "😂"), c.chips().map { it.user_id to it.emoji }, "and so does the chip")
    }

    /**
     * The other half of the swap: an ack whose payload still matches DOES delete. Stated
     * because "leaves the row alone" is only correct behaviour if the ordinary case still
     * consumes it — a CAS that never matched would look identical in the test above and would
     * leave every react in the queue forever.
     */
    @Test
    fun `an ack for the payload it carried consumes the row`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        c.quiet(platform).react(MSG, "👍")

        c.sender.drainOnce()

        assertNull(c.reactRow())
        assertEquals(listOf(WireReaction(ME, "👍")), c.chips().map { WireReaction(it.user_id, it.emoji) })
    }

    /**
     * The compose transaction is the durability point: the chip and the queue entry exist
     * before a single byte has left the device. Two transactions would admit a rendered chip
     * with no queue entry — a reaction that looks applied and never will be — or a queue entry
     * with no chip.
     *
     * "No network attempt precedes the commit" is asserted from inside the handler rather than
     * by counting requests afterwards, which makes it race-free by construction: the check runs
     * whenever a request happens, so a request that overtook the commit would be caught however
     * the dispatchers were scheduled.
     */
    @Test
    fun `the chip and the queue row commit together, before any byte is transmitted`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        var sawUncommitted = false
        server.whileInFlight = {
            val committed = c.write.write {
                c.db.reactionQueries.forMessage(MSG).executeAsList().isNotEmpty() &&
                    c.db.outboxQueries.byClientIdAndOp(MSG, OpType.MSG_REACT).executeAsOneOrNull() != null
            }
            if (!committed) sawUncommitted = true
        }

        val queued = c.quiet(platform).react(MSG, "👍")

        assertTrue(queued)
        assertEquals(listOf(WireReaction(ME, "👍")), c.chips().map { WireReaction(it.user_id, it.emoji) })
        assertNotNull(c.reactRow(), "the queue entry is durable at the same instant the chip is")
        assertEquals(1, wakes, "the wake comes AFTER the commit, never before it")
        assertTrue(platform.outboxScheduler.scheduled, "and the reboot-survival schedule with it")

        c.sender.drainOnce()
        assertFalse(sawUncommitted, "no request may observe a queue row whose chip has not committed")
    }

    /**
     * Refused, and nothing written. A message with no `server_id` cannot be named on the wire,
     * so there is nothing for the payload to resolve to at attempt time.
     */
    @Test
    fun `a react against a message with no server id writes nothing and makes no request`() = runTest {
        val (platform, c, server) = signedIn()
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPending("pending-1", CID, ME, null, "not yet acked", 1_000)
        }

        val queued = c.quiet(platform).react("pending-1", "👍")

        assertFalse(queued, "the refusal is reported, not swallowed")
        assertTrue(c.chips("pending-1").isEmpty(), "no optimistic chip on a message the wire has no name for")
        assertNull(c.reactRow("pending-1"))
        assertEquals(0, wakes, "a refusal wakes nothing")
        assertEquals(emptyList(), server.paths)
    }

    /** A tombstone holds no reactions in any ordering, so there is nothing to enqueue. */
    @Test
    fun `a react against a tombstone writes nothing and makes no request`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.write.write { c.db.messageQueries.applyDelete(9_999, 5, MSG) }

        val queued = c.quiet(platform).react(MSG, "👍")

        assertFalse(queued)
        assertTrue(c.chips().isEmpty())
        assertNull(c.reactRow())
        assertEquals(emptyList(), server.paths)
    }

    /**
     * `message_gone` is terminal — `classify()` is `400..499 -> Terminal` — so the row parks
     * and the `MarkFailed` handler drops the optimistic chip. Every terminal outcome means the
     * server holds no reaction from me on that message, so this is correct with no case
     * analysis, and the chip vanishing IS the failure signal: a reaction has no bubble of its
     * own to carry an indicator.
     */
    @Test
    fun `a terminal message_gone parks the row and removes the optimistic chip`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quiet(platform).react(MSG, "👍")
        assertEquals(1, c.chips().size, "the chip is there to be removed")
        server.failure = HttpStatusCode.Gone

        c.sender.drainOnce()

        val row = assertNotNull(c.reactRow())
        assertEquals("failed", row.state)
        assertEquals(ErrorCode.MESSAGE_GONE.wire, row.last_error, "the reason survives for a manual retry to act on")
        assertTrue(c.chips().isEmpty(), "there is no failed-reaction UI — the chip going away is the whole signal")
    }

    /** A transient status is not terminal, so neither the row nor the chip is touched. */
    @Test
    fun `a transient failure keeps the row queued and leaves the chip alone`() = runTest {
        val (platform, c, server) = signedIn()
        c.seed()
        c.quiet(platform).react(MSG, "👍")
        server.failure = HttpStatusCode.ServiceUnavailable

        c.sender.drainOnce()

        val row = assertNotNull(c.reactRow())
        assertEquals("queued", row.state, "5xx is transient: a react composed against a flaky network still delivers")
        assertEquals(1L, row.attempts)
        assertEquals(1, c.chips().size, "and the user's chip stays put while it retries")
    }

    /**
     * The regression fence for the expiry path. The 24-hour sweep is the one terminal outcome
     * that never reaches `MarkFailed`: `expireOlderThan` is a bulk `UPDATE` that emits no
     * event, so no `OutboxEffect` is produced and `OutboxEvent.Expired` has no producer at all.
     *
     * Left unreconciled the abandoned react leaves a chip claiming a reaction the server never
     * received — and nothing corrects it: the react never reached the server, so the message
     * allocated no new `rev`, so it appears in no later delta and no authoritative list is ever
     * sent to replace the chip. It would stand until a reinstall. Hence `Sender.expireStale`,
     * which is the sweep and this one reconciliation together.
     */
    @Test
    fun `an expired react parks its row and drops the chip the server never received`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed()
        c.quiet(platform).react(MSG, "👍")

        platform.clock.advanceBy(DAY_MS - 1)
        c.sender.expireStale()
        assertEquals("queued", assertNotNull(c.reactRow()).state, "a row composed exactly 24 hours ago is still queued")
        assertEquals(1, c.chips().size)

        platform.clock.advanceBy(2)
        c.sender.expireStale()

        val row = assertNotNull(c.reactRow())
        assertEquals("failed", row.state)
        assertEquals("expired", row.last_error)
        assertTrue(c.chips().isEmpty(), "an abandoned react must not leave a chip no sync will ever correct")
    }

    /**
     * The sweep's reconciliation is scoped to the message it abandoned and to this device's
     * own user. Another participant's reaction is server state this device merely mirrors, and
     * an unrelated message's chip has nothing to do with the row that expired.
     */
    @Test
    fun `the expiry sweep drops only my chip on only the message it abandoned`() = runTest {
        val (platform, c, _) = signedIn()
        c.seed(id = MSG)
        c.seed(id = "srv-2", seq = 2)
        val quiet = c.quiet(platform)
        quiet.react(MSG, "👍")
        c.write.write {
            c.db.reactionQueries.upsertOne(MSG, "peer", "❤️")
            c.db.reactionQueries.upsertOne("srv-2", ME, "🙏")
        }

        platform.clock.advanceBy(DAY_MS + 1)
        c.sender.expireStale()

        assertEquals(listOf("peer"), c.chips().map { it.user_id }, "only my own row goes; a peer's is server state")
        assertEquals(1, c.chips("srv-2").size, "and a message the sweep did not abandon is untouched")
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val MSG = "srv-1"
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
