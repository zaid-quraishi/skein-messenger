package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.data.Timestamps
import chat.skein.data.upsertFromServer
import chat.skein.net.SkeinJson
import chat.skein.net.SocketEvent
import chat.skein.net.WireMessage
import chat.skein.net.WirePoll
import chat.skein.net.WirePollOption
import chat.skein.net.WireSticker
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The poll sidecar's apply paths, driven end to end through a real [AppContainer] against
 * in-memory SQLite so the generated queries, the transaction runner and the real frame decoder
 * are the real ones.
 */
class PollSiblingTest {

    private fun container() = AppContainer(TestPlatform())

    private val poll = WirePoll(
        options = listOf(WirePollOption("Chai", listOf("u1")), WirePollOption("Coffee", emptyList())),
        multi = false,
        closedAt = null,
    )

    private fun wire(serverId: String = "srv-1", rev: Long = 4) = WireMessage(
        id = serverId,
        clientId = null,
        conversationId = "conv1",
        senderId = "peer",
        seq = 2,
        rev = rev,
        type = "poll",
        body = "Chai or coffee?",
        createdAt = "2026-08-30T10:00:00.000Z",
        poll = poll,
        expiresAt = "2026-08-31T10:00:00.000Z",
        // And the sticker reference, the ELEVENTH — a poll never carries one in production, but
        // the fixture is a completeness rig, not a realism one: what it proves is that every
        // path passes every sibling on.
        sticker = WireSticker(id = "stk-9", packId = "p1", width = 512, height = 256),
    )

    private fun AppContainer.options(localId: String = "srv-1") =
        db.pollQueries.pollPage("conv1", Long.MAX_VALUE, 50).executeAsList().filter { it.local_id == localId }

    private fun AppContainer.votes(localId: String = "srv-1", me: String = "u1") =
        db.pollQueries.pollVotePage(me, "conv1", Long.MAX_VALUE, 50).executeAsList().filter { it.local_id == localId }

    /**
     * The one assertion every path owes, written once: the options arrived in order, and the
     * tally came with them.
     */
    private fun AppContainer.assertStoredTheSibling(path: String) {
        assertEquals(listOf("Chai", "Coffee"), options().map { it.label }, "$path stored no poll options")
        val tally = votes()
        assertEquals(1, tally.size, "$path stored no votes")
        assertEquals(0L, tally.single().option_idx)
        assertTrue(tally.single().mine == true, "$path lost which option is this device's")
        val page = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50)
            .executeAsList().single { it.local_id == "srv-1" }
        assertEquals(
            Timestamps.parseMillis("2026-08-31T10:00:00.000Z"),
            page.expires_at,
            "$path stored no expiry stamp",
        )
        assertEquals("stk-9", page.st_sticker_id, "$path stored no sticker reference")
        assertEquals(256L, page.st_height, "$path lost the sticker's dimensions")
    }

    @Test
    fun `every inbound path stores the poll beside its message`() = runTest {
        container().let { c ->
            c.applier.apply(SocketEvent.MsgNew("conv1", wire()))
            c.assertStoredTheSibling("the socket's msg.new")
        }

        // 2. The sync batch — the path a vote actually converges on, since a vote bumps the
        //    message's `rev` and its own frame is best-effort.
        container().let { c ->
            c.messages.applyServerMessages("conv1", listOf(wire()))
            c.assertStoredTheSibling("applyServerMessages")
        }

        run {
            val platform = TestPlatform()
            platform.handler = { request ->
                if (request.url.encodedPath.endsWith("/sync")) {
                    val message = SkeinJson.encodeToString(WireMessage.serializer(), wire())
                    respond(
                        """{"v":1,"t":"sync.request","d":{"batches":[{"cid":"conv1","last_rev":4,"last_seq":2,"messages":[$message]}]}}""",
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                } else {
                    respondError(HttpStatusCode.NotImplemented)
                }
            }
            val c = AppContainer(platform)
            c.session.save(token = "t", userId = "u1", deviceId = "d1")
            c.write.write { c.db.conversationQueries.insertStubIfAbsent("conv1", "dm") }
            c.syncEngine.syncConversation("conv1")
            c.assertStoredTheSibling("the sync engine's applyBatch")
        }
    }

    @Test
    fun `a poll update frame replaces the whole tally`() = runTest {
        val c = container()
        c.applier.apply(SocketEvent.MsgNew("conv1", wire(rev = 4)))

        c.applier.apply(
            SocketEvent.PollUpdate(
                "conv1",
                "srv-1",
                rev = 5,
                poll = WirePoll(
                    options = listOf(
                        WirePollOption("Chai", listOf("u1", "u2")),
                        WirePollOption("Coffee", listOf("u3")),
                    ),
                    multi = false,
                    closedAt = null,
                ),
            ),
        )

        val tally = c.db.pollQueries.pollVotePage("u1", "conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(2, tally.size, "both options now hold votes")
        assertEquals(2L, tally.first { it.option_idx == 0L }.c)
        assertEquals(1L, tally.first { it.option_idx == 1L }.c)
    }

    @Test
    fun `a poll update below the stored rev is discarded whole`() = runTest {
        val c = container()
        c.applier.apply(SocketEvent.MsgNew("conv1", wire(rev = 20)))

        // The out-of-order frame: it carries an EMPTY tally, so applying it would read as a
        // mass retraction — which is what makes this guard worth having rather than tidy.
        c.applier.apply(
            SocketEvent.PollUpdate(
                "conv1",
                "srv-1",
                rev = 19,
                poll = WirePoll(
                    options = listOf(WirePollOption("Chai", emptyList()), WirePollOption("Coffee", emptyList())),
                    multi = false,
                    closedAt = null,
                ),
            ),
        )

        assertEquals(1, c.votes().size, "a reordered frame must not roll a displayed tally backwards")
    }

    @Test
    fun `a tombstone drops the options and the tally`() = runTest {
        val c = container()
        c.applier.apply(SocketEvent.MsgNew("conv1", wire(rev = 4)))

        c.applier.apply(
            SocketEvent.MsgDelete(
                conversationId = "conv1",
                messageId = "srv-1",
                seq = 2,
                rev = 5,
                deletedAt = "2026-08-30T10:05:00.000Z",
            ),
        )

        assertEquals(emptyList(), c.options().map { it.label }, "a tombstoned poll keeps no options")
        assertEquals(0, c.votes().size, "a tombstoned poll keeps no tally")
    }

    @Test
    fun `a message row carrying no poll clears one that is stored`() = runTest {
        val c = container()
        c.applier.apply(SocketEvent.MsgNew("conv1", wire(rev = 4)))
        assertEquals(2, c.options().size)

        // Absence is authoritative on this wire — the rule `reactions` and `link_preview` both
        // state — so a later row with no poll is a removal, not "leave it alone".
        c.applier.apply(SocketEvent.MsgNew("conv1", wire(rev = 5).copy(poll = null)))

        assertEquals(emptyList(), c.options().map { it.label })
    }

    /** A pending local poll must survive its own acknowledgement rather than being wiped. */
    @Test
    fun `an optimistic poll is replaced by the server's own copy`() = runTest {
        val c = container()
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent("conv1", "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "cli-1", serverId = null, cid = "conv1", senderId = "me", parentId = null,
                seq = null, rev = null, type = "poll", body = "Chai or coffee?", createdAt = 1_000,
                localCreatedAt = 1_000, editedAt = null, deletedAt = null,
            )
            // What `sendPoll` writes at compose time: labels, no votes, UNGATED — the pending
            // row's rev is NULL, and a rev gate compared with NULL never passes.
            c.db.pollQueries.insertOptionLocal("cli-1", 0, "Chai", 0, 0)
            c.db.pollQueries.insertOptionLocal("cli-1", 1, "Coffee", 0, 0)
        }

        // The ack arrives carrying the same client id, so it lands on the SAME local row.
        c.applier.apply(
            SocketEvent.MsgNew("conv1", wire(rev = 4).copy(id = "srv-1", clientId = "cli-1")),
        )

        val options = c.db.pollQueries.pollPage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(listOf("Chai", "Coffee"), options.map { it.label }, "the acked poll keeps its options")
        assertEquals(listOf("cli-1", "cli-1"), options.map { it.local_id }, "and stays one row, not two")
    }

    /** The fourth path a sibling reaches the store by: this device's own compose transaction. */
    @Test
    fun `the compose transaction itself stores the sibling before any acknowledgement`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.messages.sendPoll("conv1", "Chai or coffee?", listOf("Chai", "Coffee"), multi = false)
        assertEquals(
            listOf("Chai", "Coffee"),
            c.db.pollQueries.pollPage("conv1", Long.MAX_VALUE, 50).executeAsList().map { it.label },
            "the sender's own poll must render its options before the ack",
        )

        val contactId = c.messages.sendContact("conv1", "2", "asha", "Asha")
        val locationId = c.messages.sendLocation("conv1", 12.9716, 77.5946, "Bengaluru")
        val page = c.db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50)
            .executeAsList().associateBy { it.local_id }
        assertEquals("Asha", page.getValue(contactId).cc_display_name, "the sender's own card must render before the ack")
        assertEquals("Bengaluru", page.getValue(locationId).lc_label, "the sender's own location must render before the ack")

        // The expiry stamp, the same pre-ack property: with the timer on, a fresh send carries
        // the glyph's fact immediately; the earlier sends, born before the timer, carry none —
        // the timer at send governs, locally too.
        c.write.write { c.db.conversationQueries.setDisappearSeconds(86_400, "conv1") }
        val stamped = c.messages.send("conv1", "under the timer")

        // The sticker compose path: the picker only offers what the mirror holds, so the
        // mirror row precedes the send — and the sender's own reference must land before the
        // ack, dimensions included.
        c.write.write {
            c.db.stickerQueries.insertPack("p1", "moods", "Moods", 1, null, null, null)
            c.db.stickerQueries.insertSticker("stk-1", "p1", 0, 512, 512, null, 0)
        }
        val stickered = requireNotNull(c.messages.sendSticker("conv1", "stk-1"))

        val after = c.db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50)
            .executeAsList().associateBy { it.local_id }
        assertTrue(after.getValue(stamped).expires_at != null, "the sender's own stamp must land before the ack")
        assertEquals(null, after.getValue(contactId).expires_at, "a message born before the timer stays unstamped")
        assertEquals("stk-1", after.getValue(stickered).st_sticker_id, "the sender's own sticker must land before the ack")

        // And a sticker the mirror does not hold refuses to compose at all.
        assertEquals(null, c.messages.sendSticker("conv1", "stk-unknown"))
    }
}
