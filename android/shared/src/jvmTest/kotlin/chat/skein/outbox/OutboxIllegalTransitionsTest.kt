package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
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
import kotlin.test.assertNull

class OutboxIllegalTransitionsTest {

    @Test
    fun `an ack for a message the user deleted while it was in flight does not resurrect it`() = runTest {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")

        // The mock server accepts the send — but, in the exact window between the request
        // leaving the device and the response arriving, the user taps delete. Performing the
        // delete FROM inside the handler is what pins down that precise race: the outbox and
        // message rows are gone locally before Sender ever sees the response.
        platform.handler = { request ->
            val sent = (request.body as? TextContent)?.text
            val clientId = sent?.let { SkeinJson.decodeFromString(Envelope.serializer(), it).id }
            if (request.url.encodedPath.endsWith("/messages") && clientId != null) {
                container.messages.deleteUnacknowledged(clientId)
                respond(
                    content = SkeinJson.encodeToString(
                        Envelope.serializer(),
                        Envelope.of(
                            OpType.MSG_SEND,
                            d = SkeinJson.encodeToJsonElement(
                                MsgAck.serializer(),
                                MsgAck(clientId = clientId, messageId = "srv-1", seq = 1, rev = 1),
                            ),
                        ),
                    ),
                    status = HttpStatusCode.Created,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }

        val clientId = container.messages.send("conv1", "hello")

        container.sender.drainOnce()

        assertNull(
            container.db.messageQueries.byLocalId(clientId).executeAsOneOrNull(),
            "a message the user deleted must not be resurrected by a late-arriving ack",
        )
        assertNull(
            container.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull(),
            "nor should its outbox row come back",
        )
    }

    @Test
    fun `a react row that outlived its message fails awaiting_ack and transmits nothing`() = runTest {
        val platform = TestPlatform()
        val requests = mutableListOf<String>()
        platform.handler = { request ->
            requests += request.url.encodedPath
            respondError(HttpStatusCode.NotImplemented)
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        container.write.write {
            container.db.conversationQueries.insertStubIfAbsent("conv1", "dm")
            // Composed NOW, not at epoch zero: `drainOnce` opens with the 24-hour sweep, and a
            // row dated 0 is parked by it before the arm under test is ever reached.
            container.db.outboxQueries.enqueue(
                OpType.MSG_REACT,
                "vanished",
                "conv1",
                """{"emoji":"👍"}""",
                0,
                platform.clock.nowMillis(),
            )
        }

        container.sender.drainOnce()

        val row = assertNotNull(container.db.outboxQueries.byClientIdAndOp("vanished", OpType.MSG_REACT).executeAsOneOrNull())
        assertEquals("queued", row.state, "awaiting_ack is transient — the message may yet arrive")
        assertEquals("awaiting_ack", row.last_error, "and it is named, rather than surfacing as a NullPointerException")
        assertEquals(1L, row.attempts, "one attempt, then a backoff, rather than a hot loop")
        assertEquals(emptyList(), requests, "a message the wire has no name for produces no request at all")
    }
}
