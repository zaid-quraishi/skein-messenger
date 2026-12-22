package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.data.MessageRepository
import chat.skein.data.StagedMedia
import chat.skein.data.state
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.platform.TestPlatform
import chat.skein.ui.ConversationViewModel
import chat.skein.ui.TestScreens
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForwardOpsTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    // `ConversationViewModel`'s flows are built on `viewModelScope`, which is Main.
    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    // --- the fake server ---------------------------------------------------

    /**
     * The three endpoints a forward can touch, and no others: the upload that creates a source
     * worth forwarding, the derive, and the ordinary send both halves of a forward end at.
     */
    private class Server {
        val paths = mutableListOf<String>()

        /** destination conversation id → the payload it was sent, in wire order. */
        val sends = mutableListOf<Pair<String, SendPayload>>()

        /** The SOURCE attachment id each derive named, taken off the route segment. */
        val derives = mutableListOf<String>()

        /** Set to make the next derive fail; cleared after it fires. */
        var deriveFailure: HttpStatusCode? = null

        /** Set to make every send throw a transport error, i.e. a kill between the two rows. */
        var sendsThrow = false

        private var nextDerived = 0

        /**
         * Monotonic across `sends.clear()`, deliberately: `message.server_id` is UNIQUE, and a
         * counter derived from the list's size would re-issue `srv-1` after a clear.
         */
        private var nextMessage = 0

        fun mintDerived(): String = "der-${++nextDerived}"

        fun mintMessage(): Int = ++nextMessage

        fun sendsTo(conversationId: String): List<SendPayload> = sends.filter { it.first == conversationId }.map { it.second }
    }

    private fun TestPlatform.serve(server: Server) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            when {
                path.endsWith("/derive") -> {
                    server.derives += path.substringAfter("/attachments/").substringBefore("/derive")
                    val failure = server.deriveFailure
                    if (failure != null) {
                        server.deriveFailure = null
                        respond(
                            """{"error":{"code":"attachment_not_found","message":"not found"}}""",
                            failure,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        // `201` with the ordinary nine-key attachment object -- byte-identical
                        // in shape to an upload's, which is the whole point of the endpoint.
                        respond(
                            attachmentJson(server.mintDerived()),
                            HttpStatusCode.Created,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

                path.endsWith("/attachments") -> respond(
                    attachmentJson(SOURCE_ATTACHMENT_ID),
                    HttpStatusCode.Created,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                path.endsWith("/messages") -> {
                    if (server.sendsThrow) throw java.io.IOException("killed between the derive and the send")
                    val envelope = SkeinJson.decodeFromString(Envelope.serializer(), String(request.body.toByteArray()))
                    val cid = path.substringAfter("/conversations/").substringBefore("/messages")
                    server.sends += cid to SkeinJson.decodeFromJsonElement(SendPayload.serializer(), envelope.d)
                    val minted = server.mintMessage()
                    respond(
                        SkeinJson.encodeToString(
                            Envelope.serializer(),
                            Envelope.of(
                                OpType.MSG_SEND,
                                d = SkeinJson.encodeToJsonElement(
                                    MsgAck.serializer(),
                                    MsgAck(
                                        clientId = envelope.id.orEmpty(),
                                        messageId = "srv-$minted",
                                        seq = minted.toLong(),
                                        rev = minted.toLong(),
                                        createdAt = "2026-08-12T10:00:00.000Z",
                                    ),
                                ),
                            ),
                        ),
                        HttpStatusCode.Created,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
    }

    // --- the rig -----------------------------------------------------------

    /**
     * Everything a test drives: the platform (for staging files), the container (for the
     * database and the real [Sender]), and [messages] — the wake-less repository every compose
     * in this file goes through. See the class docblock for why that matters here.
     */
    private class Rig(val platform: TestPlatform, val c: AppContainer, val messages: MessageRepository)

    private suspend fun rig(server: Server): Rig {
        val platform = TestPlatform()
        platform.serve(server)
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        return Rig(platform, c, c.quiet(platform))
    }

    /**
     * The same repository over the same database, with its wake recorded nowhere and performed
     * never — `OrganisationOpsTest`'s `quietMessages`, verbatim.
     */
    private fun AppContainer.quiet(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { }

    /**
     * A text message that has been acknowledged, which is the only kind that is forwardable.
     */
    private suspend fun Rig.sourceText(body: String = "the thing they said"): String {
        val id = messages.send(SOURCE_CID, body)
        c.sender.drainOnce()
        return id
    }

    /**
     * A photograph that has been uploaded and acknowledged — a real source, with a real
     * `server_id` on its attachment row and a real file stashed in `cacheDir/media/`.
     */
    private suspend fun Rig.sourcePhoto(caption: String? = "look"): String {
        val bytes = Random.nextBytes(64)
        val staged = StagedMedia(
            kind = AttachmentKind.IMAGE,
            mime = "image/jpeg",
            size = bytes.size.toLong(),
            path = platform.media.stage("source.jpg", bytes),
            thumbPath = platform.media.stage("source.jpg.t", Random.nextBytes(16)),
            width = 100,
            height = 80,
            blurhash = "LEHV6nWB2yk8pyo0adR*",
        )
        val id = messages.sendMedia(SOURCE_CID, staged, caption = caption)
        c.sender.drainOnce()
        return id
    }

    private fun Rig.outboxRow(clientId: String, op: String) = c.db.outboxQueries.byClientIdAndOp(clientId, op).executeAsOneOrNull()

    // --- text: N ordinary sends, and nothing else --------------------------

    @Test
    fun `a text forward is three ordinary sends with distinct client ids and no derive`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourceText()
        server.sends.clear()

        val ids = r.messages.forward(source, listOf("a", "b", "c"))

        assertEquals(3, ids.size)
        assertEquals(3, ids.toSet().size, "each destination mints its OWN client_id or the server deduplicates two of them away")
        assertFalse(source in ids, "a forward is a new message, never the source re-sent")

        ids.forEach { id ->
            assertNotNull(r.outboxRow(id, OpType.MSG_SEND))
            assertNull(
                r.outboxRow(id, OpType.ATT_DERIVE),
                "a text forward needs no handle on any bytes and must reach no attachment endpoint",
            )
        }

        r.c.sender.drainOnce()

        assertTrue(server.derives.isEmpty(), "no derive may be issued for text, ever")
        listOf("a", "b", "c").forEach { cid ->
            val payload = assertNotNull(server.sendsTo(cid).singleOrNull(), "exactly one send into $cid")
            assertEquals("text", payload.type)
            assertEquals("the thing they said", payload.body, "a copy of the source's body")
            assertNull(
                payload.parentMessageId,
                "a forward names no source: parent_message_id would name a message the destination cannot read",
            )
            assertNull(payload.attachmentId)
        }
    }

    /**
     * The local rows the three sends render from, which is what makes the forward visible in
     * the destination in the frame of the tap.
     */
    @Test
    fun `each forwarded text message lands as its own pending row in its own conversation`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourceText("carry me")

        val ids = r.messages.forward(source, listOf("a", "b"))

        val rows = ids.map { assertNotNull(r.c.db.messageQueries.byLocalId(it).executeAsOneOrNull()) }
        assertEquals(listOf("a", "b"), rows.map { it.conversation_id })
        assertEquals(listOf("carry me", "carry me"), rows.map { it.body })
        assertTrue(rows.all { it.seq == null }, "seq IS NULL is the definition of pending")
        assertTrue(rows.all { it.parent_message_id == null })
        // And the source is untouched by any of it.
        val srcRow = assertNotNull(r.c.db.messageQueries.byLocalId(source).executeAsOneOrNull())
        assertEquals("carry me", srcRow.body)
        assertNull(srcRow.deleted_at)
    }

    // --- media: the two-row pattern, per destination ------------------------

    /**
     * One `att.derive` and one `msg.send` per destination, derive first by `outbox.id` — which
     * is the whole of the sequencing, exactly as it is for an upload. There is no ordering
     * rule of its own because AUTOINCREMENT in one transaction already is one.
     */
    @Test
    fun `a media forward enqueues a derive and a send per destination, derive first by id`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()

        val ids = r.messages.forward(source, listOf("a", "b"))

        assertEquals(2, ids.size)
        ids.forEach { id ->
            val derive = assertNotNull(r.outboxRow(id, OpType.ATT_DERIVE))
            val send = assertNotNull(r.outboxRow(id, OpType.MSG_SEND))
            assertTrue(derive.id < send.id, "the derive must have the lower id or FIFO sequences the pair backwards")
        }
        // One head per conversation, and in each conversation it is the derive.
        assertEquals(
            ids.map { it to OpType.ATT_DERIVE }.toSet(),
            r.c.outbox.dueHeads().filter { it.conversationId in setOf("a", "b") }.map { it.clientId to it.op }.toSet(),
        )
    }

    /**
     * The acknowledgement's coupling: the derive writes the id it minted into the queued
     * send's payload through `Outbox.sq::updatePayload`, inside its own commit — so the send
     * reads one payload and joins nothing at drain time. Asserted durably, by killing the send
     * so the rewritten row is still there to read, and then on the wire.
     */
    @Test
    fun `the derive's ack rewrites its own send's payload with the derived attachment id`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()
        val forwarded = r.messages.forward(source, listOf("a")).single()

        server.sendsThrow = true
        r.c.sender.drainOnce()

        assertEquals(listOf(SOURCE_ATTACHMENT_ID), server.derives, "the derive names the SOURCE's server id, not the message's")
        assertNull(r.outboxRow(forwarded, OpType.ATT_DERIVE), "the derive row is consumed")
        val send = assertNotNull(r.outboxRow(forwarded, OpType.MSG_SEND))
        val payload = SkeinJson.decodeFromString(SendPayload.serializer(), send.payload)
        assertEquals("der-1", payload.attachmentId, "the id the derive minted, written into the send that was already queued")
        assertEquals("media", payload.type)
        assertEquals("look", payload.body, "the caption travels with the picture")

        // And the send then resumes with it, re-deriving nothing.
        server.sendsThrow = false
        r.c.outbox.clearBackoff()
        r.c.sender.drainOnce()
        assertEquals(1, server.derives.size, "a resumed send re-derives nothing")
        assertEquals("der-1", server.sendsTo("a").single().attachmentId)
    }

    /**
     * The derived row is bound to the forwarded message's own local row, and the message's own
     * attachment id — never the source's — is what the destination is told about.
     */
    @Test
    fun `the forwarded message carries its own derived attachment, and the source keeps its own`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()
        val forwarded = r.messages.forward(source, listOf("a")).single()

        r.c.sender.drainOnce()

        val theirs = assertNotNull(r.c.db.attachmentQueries.byLocalId(forwarded).executeAsOneOrNull())
        val mine = assertNotNull(r.c.db.attachmentQueries.byLocalId(source).executeAsOneOrNull())
        assertEquals("der-1", theirs.server_id)
        assertEquals(SOURCE_ATTACHMENT_ID, mine.server_id, "the source's binding is unchanged by the forward")
        assertTrue(theirs.server_id != mine.server_id, "two rows, two ids — sharing is on the server's storage key and nowhere else")
    }

    @Test
    fun `the forwarded attachment row carries the source's local path, so nothing is downloaded`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()
        val held = assertNotNull(r.c.db.attachmentQueries.byLocalId(source).executeAsOneOrNull())
        assertEquals(AttachmentState.HELD, held.state(), "the source must be holding its bytes or this test proves nothing")

        val forwarded = r.messages.forward(source, listOf("a")).single()

        val copy = assertNotNull(r.c.db.attachmentQueries.byLocalId(forwarded).executeAsOneOrNull())
        assertEquals(held.local_path, copy.local_path, "the same file on disk, named by both rows")
        assertEquals(held.thumb_path, copy.thumb_path)
        assertEquals(AttachmentState.HELD, copy.state(), "HELD is what 'no download will be scheduled' means")
        assertEquals(held.kind, copy.kind)
        assertEquals(held.mime, copy.mime)
        assertEquals(held.size, copy.size)
        assertEquals(held.blurhash, copy.blurhash)
        assertNull(copy.server_id, "and no server id until the derive lands")

        // The sweep asks the store which paths are CLAIMED rather than parsing filenames, so a
        // path two rows name is claimed twice over and neither row's bytes are reaped.
        val claimed = r.c.db.attachmentQueries.claimedPaths().executeAsList()
        assertEquals(2, claimed.count { it.local_path == held.local_path }, "both rows claim the one file")

        // And the ack leaves the paths alone: `applyDerive` deliberately does not `stash`,
        // which would move the file out from under the source.
        r.c.sender.drainOnce()
        val after = assertNotNull(r.c.db.attachmentQueries.byLocalId(forwarded).executeAsOneOrNull())
        assertEquals(held.local_path, after.local_path, "the derive's ack must not move a file it does not own")
        assertEquals(
            held.local_path,
            r.c.db.attachmentQueries.byLocalId(source).executeAsOneOrNull()?.local_path,
            "and the source must still be holding its own picture",
        )
    }

    // --- failure ------------------------------------------------------------

    @Test
    fun `a permanently failed derive parks its own send and leaves the other destinations alone`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()
        server.sends.clear()

        val ids = r.messages.forward(source, listOf("a", "b", "c"))
        server.deriveFailure = HttpStatusCode.NotFound
        r.c.sender.drainOnce()

        val failed = ids.filter { r.outboxRow(it, OpType.ATT_DERIVE)?.state == "failed" }
        assertEquals(1, failed.size, "exactly one derive was refused")
        val parked = assertNotNull(r.outboxRow(failed.single(), OpType.MSG_SEND))
        assertEquals("failed", parked.state, "a parked derive must take its send down with it, or dueHeads promotes it")
        assertEquals("attachment_not_found", parked.last_error, "one failed bubble, one reason")

        (ids - failed.toSet()).forEach { id ->
            assertNull(r.outboxRow(id, OpType.ATT_DERIVE), "an untouched destination drains")
            assertNull(r.outboxRow(id, OpType.MSG_SEND))
        }
        assertEquals(2, server.sends.size, "two of three landed; the third failed on its own")
        assertTrue(
            server.sends.all { it.second.attachmentId != null },
            "no media send may reach the wire without an attachment id",
        )
    }

    /**
     * Manual retry re-queues both rows of the failed destination, in id order, with no `op`
     * filter needed anywhere — `requeueFailed` never learned about this op and never has to.
     */
    @Test
    fun `a manual retry of a failed forward re-queues its derive and its send`() = runTest {
        val server = Server()
        val r = rig(server)
        val source = r.sourcePhoto()
        val forwarded = r.messages.forward(source, listOf("a")).single()
        server.deriveFailure = HttpStatusCode.NotFound
        r.c.sender.drainOnce()

        r.c.sender.requeue(forwarded)

        val derive = assertNotNull(r.outboxRow(forwarded, OpType.ATT_DERIVE))
        val send = assertNotNull(r.outboxRow(forwarded, OpType.MSG_SEND))
        assertEquals("queued", derive.state)
        assertEquals("queued", send.state)
        assertEquals(0L, derive.attempts)
        assertNull(derive.last_error)

        r.c.sender.drainOnce()
        assertEquals(2, server.derives.size, "the retry derived under the same source id")
        assertEquals("der-1", server.sendsTo("a").single().attachmentId)
    }

    // --- the refusals, which are the belt behind the hidden affordance ------

    @Test
    fun `an unacknowledged message, a tombstone and an unknown id are all refused with nothing written`() = runTest {
        val server = Server()
        val r = rig(server)

        // A tombstone holds no content to carry.
        val acked = r.sourceText("gone soon")
        r.messages.delete(acked)
        // Never acknowledged: no seq, so the wire has no name for it and it may still fail.
        val pending = r.messages.send(SOURCE_CID, "still going")

        // Snapshot AFTER the arrangement, so what follows measures only the refusals.
        val queuedBefore = r.c.db.outboxQueries.queuedCount().executeAsOne()

        assertEquals(emptyList(), r.messages.forward(pending, listOf("a")))
        assertEquals(emptyList(), r.messages.forward(acked, listOf("a")))
        assertEquals(emptyList(), r.messages.forward("no-such-local-id", listOf("a")))
        assertEquals(emptyList(), r.messages.forward(acked, emptyList()), "no destinations, nothing to do")

        assertEquals(
            queuedBefore,
            r.c.db.outboxQueries.queuedCount().executeAsOne(),
            "a refusal writes no local row, no queue row and issues no request",
        )
    }

    /**
     * A media message whose upload has not been acknowledged has no server id, so there is no
     * handle on the bytes — refused rather than degraded into a caption-only text send.
     */
    @Test
    fun `a media message with no server id on its attachment is refused rather than sent as text`() = runTest {
        val server = Server()
        val r = rig(server)
        val bytes = Random.nextBytes(32)
        val staged = StagedMedia(
            kind = AttachmentKind.IMAGE,
            mime = "image/jpeg",
            size = bytes.size.toLong(),
            path = r.platform.media.stage("unsent.jpg", bytes),
            thumbPath = null,
            width = 10,
            height = 10,
            blurhash = "LEHV6nWB2yk8pyo0adR*",
        )
        val id = r.messages.sendMedia(SOURCE_CID, staged, caption = "not yet")

        // Give the MESSAGE a seq without giving its attachment a server id, so `menuable()`
        // would let the affordance be drawn and only this refusal is left standing.
        r.c.write.write {
            r.c.db.messageQueries.upsertFromServer(
                localId = id,
                serverId = "srv-x",
                cid = SOURCE_CID,
                senderId = "me",
                parentId = null,
                seq = 1L,
                rev = 1L,
                type = "media",
                body = "not yet",
                createdAt = 1L,
                localCreatedAt = 1L,
                editedAt = null,
                deletedAt = null,
            )
        }

        assertEquals(emptyList(), r.messages.forward(id, listOf("a")))
        assertTrue(server.sends.none { it.first == "a" }, "no send, and certainly not a text one carrying the caption")
    }

    /**
     * The cap is enforced on selection, before anything is enqueued, so a user is never
     * allowed to build a selection the product will then refuse.
     *
     * It is an interface bound and this test is the honest statement of that: what it asserts
     * is that the picker refuses the sixth tap, not that the server counts anything. The
     * server sees N unrelated ordinary sends with nothing grouping them, and its protection
     * against bulk redistribution is the `send` limiter it already applies to every message.
     */
    @Test
    fun `the picker refuses a sixth conversation before anything is enqueued`() = runTest {
        val server = Server()
        val r = rig(server)
        val vm = screens.open(ConversationViewModel(r.c, SOURCE_CID))
        vm.beginForward(listOf(r.sourceText()))

        val five = (1..MessageRepository.MAX_FORWARD_DESTINATIONS).map { "c$it" }
        five.forEach { assertTrue(vm.toggleForwardTarget(it), "the first five are accepted") }
        assertEquals(five.toSet(), vm.forwardTo.value)

        assertFalse(vm.toggleForwardTarget("c6"), "the sixth is refused")
        assertEquals(five.toSet(), vm.forwardTo.value, "and the refusal changes nothing")
        assertTrue(server.sends.none { it.first == "c6" }, "nothing was enqueued and nothing was sent")

        // Deselection is never refused, and it makes room again — which is what the inline
        // sentence in the sheet promises the user.
        assertTrue(vm.toggleForwardTarget("c1"))
        assertTrue(vm.toggleForwardTarget("c6"))
        assertEquals((five - "c1").toSet() + "c6", vm.forwardTo.value)
    }

    /** Cancelling forgets the selection, so the next gesture does not inherit it. */
    @Test
    fun `cancelling the picker clears both the source and the selection`() = runTest {
        val server = Server()
        val r = rig(server)
        val vm = screens.open(ConversationViewModel(r.c, SOURCE_CID))
        vm.beginForward(listOf(r.sourceText()))
        assertTrue(vm.toggleForwardTarget("a"))

        vm.cancelForward()

        assertNull(vm.forwarding.value)
        assertEquals(emptySet(), vm.forwardTo.value)
    }

    private companion object {
        const val SOURCE_CID = "src"
        const val SOURCE_ATTACHMENT_ID = "att-source"

        /**
         * The nine-key object, identical in shape for an upload and for a derive — which is
         * exactly why the client needs no second decoder for one.
         */
        fun attachmentJson(id: String) = """
            {"attachment":{"id":"$id","kind":"image","mime":"image/webp","size":4242,
             "width":1600,"height":1200,"duration_ms":null,"blurhash":"LKO2?U%2Tw=w","evicted":false}}
        """.trimIndent()
    }
}
