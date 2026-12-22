package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.data.StagedMedia
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentUploadTest {

    // --- the fake server ---------------------------------------------------

    /**
     * Behaves like the real endpoint in the two respects the client depends on: it
     * deduplicates on `upload_key`, answering a replay with the ORIGINAL attachment and a
     * `200` instead of a `201`, and its two responses are byte-identical.
     */
    private class Server {
        val paths = mutableListOf<String>()
        val uploadKeys = mutableListOf<String>()

        /** What the request builder's headers carried — never `application/json`. */
        val uploadHeaderTypes = mutableListOf<String?>()

        /** What the engine actually writes: `mergeHeaders` prefers the body's own type. */
        val uploadBodyTypes = mutableListOf<String?>()
        val uploadBodies = mutableListOf<String>()
        val sends = mutableListOf<SendPayload>()

        /** Counts every attempt that reached the endpoint, including the ones that die there. */
        var uploadAttempts = 0

        /** upload_key → the attachment id minted for it. The server's idempotency, modelled. */
        private val minted = mutableMapOf<String, String>()
        private var nextId = 1

        /** Set to make the next upload fail; cleared after it fires. */
        var uploadFailure: HttpStatusCode? = null

        /** Set to make the next upload throw a transport error, i.e. a kill or a dead radio. */
        var uploadThrows = false

        val uploadCalls get() = uploadKeys.size

        fun attachmentIdFor(key: String): String? = minted[key]

        fun mint(key: String): Pair<String, Boolean> {
            val existing = minted[key]
            if (existing != null) return existing to false
            val id = "att-${nextId++}"
            minted[key] = id
            return id to true
        }
    }

    // --- fixtures ----------------------------------------------------------

    private fun staged(
        platform: TestPlatform,
        name: String,
        kind: String = AttachmentKind.IMAGE,
        bytes: ByteArray = Random.nextBytes(64),
    ): StagedMedia {
        val path = platform.media.stage(name, bytes)
        val thumb = platform.media.stage("$name.t", Random.nextBytes(16))
        return StagedMedia(
            kind = kind,
            mime = "image/jpeg",
            size = bytes.size.toLong(),
            path = path,
            thumbPath = thumb,
            width = 100,
            height = 80,
            blurhash = "LEHV6nWB2yk8pyo0adR*",
        )
    }

    private fun TestPlatform.serve(server: Server) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            when {
                path.endsWith("/attachments") -> {
                    server.uploadAttempts += 1
                    if (server.uploadThrows) {
                        server.uploadThrows = false
                        // A dead radio, a killed process, a dropped connection: transport,
                        // never a status. `classify()` must treat it as transient.
                        throw java.io.IOException("connection reset")
                    }
                    val body = String(request.body.toByteArray())
                    server.uploadBodies += body
                    server.uploadHeaderTypes += request.headers[HttpHeaders.ContentType]
                    server.uploadBodyTypes += request.body.contentType?.toString()
                    val key = UPLOAD_KEY.find(body)?.groupValues?.get(1).orEmpty()
                    server.uploadKeys += key
                    val failure = server.uploadFailure
                    if (failure != null) {
                        server.uploadFailure = null
                        respond(
                            """{"error":{"code":"attachment_too_large","message":"too big","fields":{"kind":["image"],"cap_bytes":["10485760"]}}}""",
                            failure,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        val (id, created) = server.mint(key)
                        respond(
                            attachmentJson(id),
                            if (created) HttpStatusCode.Created else HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

                path.endsWith("/messages") -> {
                    val envelope = SkeinJson.decodeFromString(Envelope.serializer(), String(request.body.toByteArray()))
                    server.sends += SkeinJson.decodeFromJsonElement(SendPayload.serializer(), envelope.d)
                    respond(
                        SkeinJson.encodeToString(
                            Envelope.serializer(),
                            Envelope.of(
                                OpType.MSG_SEND,
                                d = SkeinJson.encodeToJsonElement(
                                    MsgAck.serializer(),
                                    MsgAck(
                                        clientId = envelope.id.orEmpty(),
                                        messageId = "srv-${server.sends.size}",
                                        seq = server.sends.size.toLong(),
                                        rev = server.sends.size.toLong(),
                                        // The real server always sends it, and `applyAck`'s
                                        // `sort_at = MAX(sort_at, :createdAt)` is NULL if
                                        // either side is — omitting it here would test a shape
                                        // the wire never produces.
                                        createdAt = "2026-08-09T10:00:00.000Z",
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

    /** A container whose background drain is stopped before it can start. */
    private fun container(platform: TestPlatform): AppContainer = AppContainer(platform).also { it.appScope.cancel() }

    private suspend fun signedIn(server: Server): Pair<TestPlatform, AppContainer> {
        val platform = TestPlatform()
        platform.serve(server)
        val container = container(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return platform to container
    }

    // --- durability --------------------------------------------------------

    /**
     * The compose transaction is the durability point, exactly as it is for a text send: the
     * message row, the attachment row and BOTH queue rows exist before a single byte has left
     * the device. Two transactions would admit a rendered photo with no queue entry, or half a
     * queue.
     */
    @Test
    fun `the message, the attachment and both queue rows commit before any byte is transmitted`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)

        val clientId = c.messages.sendMedia("conv1", staged(platform, "a.jpg"), caption = "look")

        assertEquals(emptyList(), server.paths, "nothing may be transmitted by sendMedia itself")
        val message = assertNotNull(c.db.messageQueries.byLocalId(clientId).executeAsOneOrNull())
        assertEquals("media", message.type)
        assertEquals("look", message.body)
        assertNull(message.seq, "seq IS NULL is the definition of pending")

        val attachment = assertNotNull(c.db.attachmentQueries.byLocalId(clientId).executeAsOneOrNull())
        assertNull(attachment.server_id, "no server id can exist before the upload")
        assertNotNull(attachment.local_path, "the staged file is the local path from the start")

        assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull())
        assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull())
    }

    /**
     * The upload row's AUTOINCREMENT id is lower because it is inserted first in the same
     * transaction, so `dueHeads` cannot return the pair the other way round. This is the whole
     * of the ordering — there is deliberately no chaining check on top of it.
     */
    @Test
    fun `the upload row sorts before its send row and is the conversation's only head`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        val clientId = c.messages.sendMedia("conv1", staged(platform, "b.jpg"))

        val upload = assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull())
        val send = assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull())
        assertTrue(upload.id < send.id, "the upload must have the lower id or FIFO sequences the pair backwards")

        assertEquals(listOf(upload.id), c.outbox.dueHeads().map { it.id }, "only the upload is due")
    }

    // --- the happy path ----------------------------------------------------

    @Test
    fun `the send is not attempted before the upload yields an id, and carries that id when it is`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        val clientId = c.messages.sendMedia("conv1", staged(platform, "c.jpg"), caption = "hi")

        c.sender.drainOnce()

        assertEquals(
            listOf("/api/v1/attachments", "/api/v1/conversations/conv1/messages"),
            server.paths,
            "the upload must precede the send, on the wire, always",
        )
        val id = assertNotNull(server.attachmentIdFor(server.uploadKeys.single()))
        assertEquals(id, server.sends.single().attachmentId, "the send names the attachment the upload minted")
        assertEquals("media", server.sends.single().type)
        assertEquals("hi", server.sends.single().body)

        val attachment = assertNotNull(c.db.attachmentQueries.byLocalId(clientId).executeAsOneOrNull())
        assertEquals(id, attachment.server_id)
        // The server re-encodes, so its numbers win over the client's own.
        assertEquals(SERVER_SIZE, attachment.size)
        assertEquals(SERVER_WIDTH, attachment.width)
        assertEquals("image/webp", attachment.mime)

        assertNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull(), "the upload row is consumed")
        assertNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull(), "and so is the send")
    }

    @Test
    fun `the upload request is multipart with a boundary, not the inherited JSON content type`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        c.messages.sendMedia("conv1", staged(platform, "d.jpg"))

        c.sender.drainOnce()

        // What the engine puts on the wire: `mergeHeaders` prefers the body's own type, and it
        // must be multipart WITH a boundary or the server sees no parts at all.
        val bodyType = assertNotNull(server.uploadBodyTypes.single())
        assertTrue(bodyType.startsWith("multipart/form-data"), "got '$bodyType'")
        assertContains(bodyType, "boundary=")
        // And the inherited header must not be sitting there ready to override it on any
        // engine or Ktor version that resolves the merge the other way round.
        val headerType = server.uploadHeaderTypes.single()
        assertTrue(
            headerType == null || headerType.startsWith("multipart/form-data"),
            "the inherited JSON content type must not survive onto the upload request; got '$headerType'",
        )

        // All three parts, under the names the server reads them by, with `meta` as a JSON
        // string part rather than eight scalar form fields.
        val body = server.uploadBodies.single()
        assertContains(body, """name="meta"""")
        assertContains(body, """name="file"""")
        assertContains(body, """name="thumb"""")
        assertContains(body, """"upload_key"""")
        // PHP populates `$_FILES` from the filename parameter and would otherwise read the
        // file part as an ordinary field.
        assertContains(body, """filename="file"""")
    }

    /** The upload key is a DISTINCT uuid, not the message's `client_id`. */
    @Test
    fun `the upload key is a distinct uuid, not the message client id`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        val clientId = c.messages.sendMedia("conv1", staged(platform, "e.jpg"))

        c.sender.drainOnce()

        val key = server.uploadKeys.single()
        assertTrue(key.isNotEmpty())
        assertTrue(key != clientId, "the upload key must not be the client id")
        assertEquals(UUID_SHAPE, key.length, "still a uuid")
    }

    // --- independence ------------------------------------------------------

    /**
     * FIFO is per conversation, so a 25 MB video in one conversation delays only the messages
     * behind it in that conversation. The later message in the SAME conversation correctly
     * waits; the message in the other one does not.
     */
    @Test
    fun `a queued upload delays only its own conversation`() = runTest {
        // Rows written straight to the queue, so no `Sender` is ever constructed and no
        // background drain can consume them between the arrangement and the assertion. This
        // test is about `dueHeads`' SQL, which is where the property lives.
        val c = container(TestPlatform())
        c.write.write {
            c.db.outboxQueries.enqueue(OpType.ATT_UPLOAD, "photo", "conv1", "{}", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "photo", "conv1", "{}", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "behind", "conv1", "{}", 0, 0)
            c.db.outboxQueries.enqueue(OpType.MSG_SEND, "elsewhere", "conv2", "{}", 0, 0)
        }

        val heads = c.outbox.dueHeads()

        assertEquals(
            listOf("photo" to OpType.ATT_UPLOAD, "elsewhere" to OpType.MSG_SEND),
            heads.map { it.clientId to it.op },
            "conv1 offers only its upload; conv2 flushes independently",
        )
        assertTrue(heads.none { it.clientId == "behind" }, "a later message in the same conversation waits")
    }

    // --- failure -----------------------------------------------------------

    @Test
    fun `a permanently failed upload fails its send in the same step and the next message still proceeds`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        server.uploadFailure = HttpStatusCode.PayloadTooLarge
        val mediaClient = c.messages.sendMedia("conv1", staged(platform, "g.jpg"))
        val behind = c.messages.send("conv1", "the next thing they typed")

        c.sender.drainOnce()

        val upload = assertNotNull(c.db.outboxQueries.byClientIdAndOp(mediaClient, OpType.ATT_UPLOAD).executeAsOneOrNull())
        val send = assertNotNull(c.db.outboxQueries.byClientIdAndOp(mediaClient, OpType.MSG_SEND).executeAsOneOrNull())
        assertEquals("failed", upload.state)
        assertEquals("failed", send.state, "a parked upload must take its send down with it, or dueHeads promotes it")
        assertEquals("attachment_too_large", upload.last_error, "the reason the bubble renders, not 'server_error'")
        assertEquals("attachment_too_large", send.last_error, "one failed bubble, one reason")

        assertTrue(
            server.sends.none { it.attachmentId == null && it.type == "media" },
            "no media send may reach the wire without an attachment id",
        )
        assertEquals(
            listOf("the next thing they typed"),
            server.sends.map { it.body },
            "the conversation's next queued message proceeds — that is what the failed-row skip is FOR",
        )
        assertNull(c.db.outboxQueries.byClientIdAndOp(behind, OpType.MSG_SEND).executeAsOneOrNull())
    }

    /** A transport error is transient, so neither row is parked and neither is skipped. */
    @Test
    fun `a transport failure leaves both rows queued and never attempts the send`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        server.uploadThrows = true
        val clientId = c.messages.sendMedia("conv1", staged(platform, "h.jpg"))

        c.sender.drainOnce()

        val upload = assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull())
        assertEquals("queued", upload.state, "no attempt cap, ever — a photo composed in airplane mode still delivers")
        assertEquals(1L, upload.attempts)
        assertEquals(emptyList(), server.sends, "the send is not reachable while the upload is queued ahead of it")
    }

    // --- restarts ----------------------------------------------------------

    /**
     * A kill mid-upload. The whole file is re-sent — there is no resumable upload and
     * inventing one buys nothing over re-sending a file the outbox is already re-sending — but
     * under the ORIGINAL key, so the server's `(uploader_id, upload_key)` unique index
     * resolves the replay to the first attachment instead of minting a second copy on disk.
     */
    @Test
    fun `a kill mid-upload re-uploads under the original key and leaves exactly one attachment`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        server.uploadThrows = true
        val clientId = c.messages.sendMedia("conv1", staged(platform, "i.jpg"))
        c.sender.drainOnce()

        // Everything in memory is rebuilt; only the durable rows and the staged file survive.
        val restarted = container(platform)
        restarted.session.load()
        restarted.outbox.clearBackoff()
        restarted.sender.drainOnce()

        assertEquals(2, server.uploadAttempts, "the file is re-sent whole — there is no resumable upload")
        assertEquals(1, server.uploadKeys.toSet().size, "under one key across the restart")
        assertEquals(1, server.uploadKeys.mapNotNull { server.attachmentIdFor(it) }.toSet().size, "exactly one attachment exists")
        assertEquals(
            server.attachmentIdFor(server.uploadKeys.first()),
            restarted.db.attachmentQueries.byLocalId(clientId).executeAsOneOrNull()?.server_id,
        )
    }

    /**
     * A kill AFTER the upload committed. The upload row is gone and the send row already
     * carries the attachment id, so the restart resumes at the send and re-uploads nothing —
     * which is the point of writing the id into the send's payload inside the upload's own
     * commit rather than joining the two tables at drain time.
     */
    @Test
    fun `a kill after the upload completed resumes at the send without re-uploading`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        val clientId = c.messages.sendMedia("conv1", staged(platform, "j.jpg"))

        // Let the upload commit, then refuse the send so the pass stops there.
        platform.handler.let { real ->
            platform.handler = { request ->
                if (request.url.encodedPath.endsWith("/messages")) throw java.io.IOException("killed") else real(request)
            }
        }
        c.sender.drainOnce()
        assertEquals(1, server.uploadCalls)
        assertNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull())

        val restarted = container(platform)
        restarted.session.load()
        platform.serve(server)
        restarted.outbox.clearBackoff()
        restarted.sender.drainOnce()

        assertEquals(1, server.uploadCalls, "nothing is re-uploaded")
        assertEquals(
            server.attachmentIdFor(server.uploadKeys.single()),
            server.sends.single().attachmentId,
            "the send resumed carrying the id the upload had already written into its payload",
        )
    }

    /**
     * Manual retry reuses both identifiers — the message's `client_id` AND the upload key —
     * and resets the schedule. `requeueFailed` has no `op` filter and never touches `payload`,
     * which is exactly why the key survives with no code of its own.
     */
    @Test
    fun `a manual retry reuses both identifiers and resets the schedule`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        server.uploadFailure = HttpStatusCode.PayloadTooLarge
        val clientId = c.messages.sendMedia("conv1", staged(platform, "k.jpg"))
        c.sender.drainOnce()
        val keyBefore = server.uploadKeys.single()

        c.sender.requeue(clientId)

        val upload = assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOneOrNull())
        val send = assertNotNull(c.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull())
        assertEquals("queued", upload.state, "requeueFailed has no op filter, so it re-queues both")
        assertEquals("queued", send.state)
        assertEquals(0L, upload.attempts)
        assertEquals(0L, upload.next_attempt_at)
        assertNull(upload.last_error)

        c.sender.drainOnce()
        assertEquals(listOf(keyBefore, keyBefore), server.uploadKeys, "the same upload key, verbatim")
        assertEquals(clientId, c.db.messageQueries.byLocalId(clientId).executeAsOne().local_id)
    }

    @Test
    fun `the 24-hour expiry measures an att_upload row from compose time, exactly as a send`() = runTest {
        val server = Server()
        val (platform, c) = signedIn(server)
        val clientId = c.messages.sendMedia("conv1", staged(platform, "l.jpg"))

        platform.clock.advanceBy(DAY_MS - 1)
        c.outbox.expireStale()
        assertEquals(
            "queued",
            c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOne().state,
            "strictly more than 24 hours; a row composed exactly 24 hours ago is still queued",
        )

        platform.clock.advanceBy(2)
        c.outbox.expireStale()
        val upload = c.db.outboxQueries.byClientIdAndOp(clientId, OpType.ATT_UPLOAD).executeAsOne()
        val send = c.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOne()
        assertEquals("failed", upload.state)
        assertEquals("expired", upload.last_error)
        assertEquals("failed", send.state, "both rows carry the same compose time, so both expire together")
    }

    /**
     * A row already in flight is never attempted twice inside a pass, whatever reloads the due
     * rows underneath it — the WorkManager timer firing mid-upload, a socket resubscribe, a
     * foreground event. Asserted on the reducer, which is where the rule lives, so the
     * property is deterministic rather than a race the test hopes to lose.
     */
    @Test
    fun `a trigger firing mid-upload starts no second upload for the same row`() {
        val reducer = OutboxReducer()
        val row = OutboxRow(1, OpType.ATT_UPLOAD, "cid-1", "conv1", "{}", 0, 0)

        val first = reducer.reduce(OutboxState(), OutboxEvent.DueRowsLoaded(listOf(row), 0))
        assertEquals(1, first.effects.filterIsInstance<OutboxEffect.Attempt>().size)

        // The timer fires: the same row is still due, and still in flight.
        val second = reducer.reduce(first.state, OutboxEvent.DueRowsLoaded(listOf(row), 0))
        assertEquals(
            emptyList(),
            second.effects.filterIsInstance<OutboxEffect.Attempt>(),
            "an in-flight upload must not be started a second time by a reload",
        )
    }

    private companion object {
        val UPLOAD_KEY = Regex("\"upload_key\"\\s*:\\s*\"([^\"]+)\"")
        const val UUID_SHAPE = 36
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val SERVER_SIZE = 4_242L
        const val SERVER_WIDTH = 1_600L

        /**
         * The nine-key object, byte-identically on `201` and `200`. Deliberately carries
         * different numbers from the client's own staged guesses, so a test that stopped
         * applying the server's authoritative metadata would fail rather than pass by
         * coincidence.
         */
        fun attachmentJson(id: String) = """
            {"attachment":{"id":"$id","kind":"image","mime":"image/webp","size":$SERVER_SIZE,
             "width":$SERVER_WIDTH,"height":1200,"duration_ms":null,"blurhash":"LKO2?U%2Tw=w","evicted":false}}
        """.trimIndent()
    }
}
