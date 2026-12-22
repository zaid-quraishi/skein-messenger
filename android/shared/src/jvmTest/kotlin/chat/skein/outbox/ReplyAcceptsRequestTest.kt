package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.ConversationDeltaResponse
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.net.WireConversation
import chat.skein.net.WireParticipant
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
import kotlin.test.assertTrue

/**
 * Replying to a message request accepts it, and this handset has to learn that from the server
 * — [Sender]'s `onAccepted`, end to end against a real [AppContainer], in [SeqGapHealTest]'s
 * arrangement and for its reason: the wiring between the ack path and the sync engine is the
 * thing under test, and a stubbed sender would assert that a lambda gets called rather than
 * that the row changes.
 */
class ReplyAcceptsRequestTest {

    /** Answers a send with an ack, and the conversation delta with a scripted row. */
    private class Server(var served: WireConversation) {
        val paths = mutableListOf<String>()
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
                                        messageId = "srv-1",
                                        seq = 1,
                                        rev = 1,
                                        createdAt = "2026-09-02T10:00:05.000Z",
                                    ),
                                ),
                            ),
                        ),
                        status = HttpStatusCode.Created,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                path.endsWith("/conversations") -> respond(
                    content = SkeinJson.encodeToString(
                        ConversationDeltaResponse.serializer(),
                        ConversationDeltaResponse(conversations = listOf(server.served)),
                    ),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
    }

    /**
     * The row as the server serves it once the request has been answered: `request` absent,
     * which the wire type decodes to false. That absence is the whole contract — a client that
     * guarded the column instead of writing it verbatim would leave the row under Requests for
     * ever with nothing failing anywhere ([chat.skein.db.RequestPredicateTest]).
     */
    private fun accepted() = WireConversation(
        id = CID,
        type = "dm",
        lastSeq = 1,
        lastRev = 1,
        participants = listOf(WireParticipant(userId = ME), WireParticipant(userId = PEER)),
    )

    /**
     * [SeqGapHealTest]'s quiet repository: `send()` otherwise ends in a real
     * `Dispatchers.Default` drain that races the assertions, and the explicit `drainOnce()`
     * below must be the only one.
     */
    private fun AppContainer.quiet(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { }

    private suspend fun signedIn(server: Server, request: Long): Pair<AppContainer, TestPlatform> {
        val platform = TestPlatform()
        platform.serve(server)
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = ME, deviceId = "d1")
        container.db.conversationQueries.upsertConversation(
            id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 0, lastRev = 0,
            lastMessageAt = null, preview = null, senderId = null,
            memberCount = null, minReadSeq = null, minDeliveredSeq = null,
            folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = null, membersCanEditInfo = null,
            request = request, pending = 0,
        )
        return container to platform
    }

    @Test
    fun `a reply to a request pulls the delta and the row stops being a request`() = runTest {
        val server = Server(served = accepted())
        val (c, platform) = signedIn(server, request = 1)

        c.quiet(platform).send(CID, "who is this")
        c.sender.drainOnce()

        assertTrue(
            server.paths.any { it.endsWith("/conversations") },
            "an acked reply inside a request must pull the metadata delta — the server accepted it, not this device",
        )
        assertEquals(
            0L,
            c.db.conversationQueries.byId(CID).executeAsOneOrNull()?.request,
            "and the ROW is what changed, so the banner, the paperclip and the Requests filing all follow one authority",
        )
    }

    /**
     * The control, and it is the half that keeps the fix cheap: an ordinary send must cost no
     * request at all. The gate is the STORED flag, read inside the transaction that was
     * already reading the row.
     */
    @Test
    fun `an ordinary send pulls nothing`() = runTest {
        val server = Server(served = accepted())
        val (c, platform) = signedIn(server, request = 0)

        c.quiet(platform).send(CID, "morning")
        c.sender.drainOnce()

        assertTrue(
            server.paths.none { it.endsWith("/conversations") },
            "a send in an accepted conversation accepts nothing, so there is nothing to learn",
        )
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "conv1"
    }
}
