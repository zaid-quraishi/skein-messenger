package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.net.SyncBatch
import chat.skein.net.SyncResponse
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SeqGapHealTest {

    /** Answers a send with a scripted seq, and `/sync` with a scripted batch. */
    private class Server(var ackSeq: Long) {
        val paths = mutableListOf<String>()
        var batch: SyncBatch? = null
    }

    private fun TestPlatform.serve(server: Server) {
        handler = { request ->
            val path = request.url.encodedPath
            server.paths += path
            when {
                path.endsWith("/messages") -> {
                    val sent = (request.body as? TextContent)?.text
                    // The ack echoes the request's own client id, like the real server.
                    val clientId = sent?.let { SkeinJson.decodeFromString(Envelope.serializer(), it).id }.orEmpty()
                    respond(
                        content = SkeinJson.encodeToString(
                            Envelope.serializer(),
                            Envelope.of(
                                OpType.MSG_SEND,
                                d = SkeinJson.encodeToJsonElement(
                                    MsgAck.serializer(),
                                    MsgAck(
                                        clientId = clientId,
                                        messageId = "srv-${server.ackSeq}",
                                        seq = server.ackSeq,
                                        rev = server.ackSeq,
                                        createdAt = "2026-08-09T10:00:05.000Z",
                                    ),
                                ),
                            ),
                        ),
                        status = HttpStatusCode.Created,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                path.endsWith("/sync") -> respond(
                    content = SkeinJson.encodeToString(
                        Envelope.serializer(),
                        Envelope.of(
                            OpType.SYNC_REQUEST,
                            d = SkeinJson.encodeToJsonElement(
                                SyncResponse.serializer(),
                                SyncResponse(batches = listOfNotNull(server.batch)),
                            ),
                        ),
                    ),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
    }

    /**
     * [clientId] on the head row mirrors the real server: `/sync` echoes `client_id` on a
     * device's OWN messages, which is what lets `applyBatch` reconcile the acked row in place
     * instead of inserting a duplicate that trips `UNIQUE(message.server_id)`.
     */
    private fun row(seq: Long, body: String = "m$seq", clientId: String? = null) = WireMessage(
        id = "srv-$seq",
        clientId = clientId,
        senderId = "peer",
        seq = seq,
        rev = seq,
        type = "text",
        body = body,
        createdAt = "2026-08-09T10:00:0$seq.000Z",
    )

    /**
     * The container's [MessageRepository] with its wake recorded rather than performed
     * (OrganisationOpsTest's arrangement, for the same reason): `send()` ends in a real
     * `Dispatchers.Default` drain, which races the assertions below — the explicit
     * `drainOnce()` is then the ONLY drain, so the heal completes before it returns.
     */
    private fun AppContainer.quiet(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { }

    private suspend fun signedIn(server: Server): Pair<AppContainer, TestPlatform> {
        val platform = TestPlatform()
        platform.serve(server)
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = ME, deviceId = "d1")
        container.messages.applyServerMessages(CID, listOf(row(1), row(2), row(3)))
        return container to platform
    }

    @Test
    fun `an ack past the frontier resyncs the conversation and fills the hole`() = runTest {
        val server = Server(ackSeq = 5)
        val (c, platform) = signedIn(server)

        val clientId = c.quiet(platform).send(CID, "mine")
        // What the resync finds on the server: the lost row and everything after it, the
        // device's own head row carrying its client_id as the real endpoint does.
        server.batch = SyncBatch(
            cid = CID,
            messages = listOf(row(4), row(5, body = "mine", clientId = clientId)),
            lastRev = 5,
            lastSeq = 5,
        )
        c.sender.drainOnce()

        assertTrue(server.paths.any { it.endsWith("/sync") }, "an ack past the frontier must trigger a conversation resync")
        assertNotNull(
            c.db.messageQueries.maxSeq(CID).executeAsOneOrNull()?.max_seq?.takeIf { it == 5L },
            "the resync applies through the acked head",
        )
        val seqs = c.db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().mapNotNull { it.seq }.sorted()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), seqs, "the transcript is contiguous again — the lost frame's row is present")
    }

    @Test
    fun `a contiguous ack does not resync`() = runTest {
        val server = Server(ackSeq = 4)
        val (c, platform) = signedIn(server)

        c.quiet(platform).send(CID, "mine")
        c.sender.drainOnce()

        assertTrue(server.paths.none { it.endsWith("/sync") }, "seq == localMax + 1 is the ordinary case and must not fetch")
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
    }
}
