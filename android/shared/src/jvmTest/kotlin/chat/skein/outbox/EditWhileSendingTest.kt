package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.MsgEditResult
import chat.skein.net.OpType
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.serialization.KSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * The queue against a server that keeps the first body it accepts for a `client_id`, as the
 * real one does.
 */
class EditWhileSendingTest {

    /** What the server holds, by `client_id`. */
    private val held = mutableMapOf<String, String>()
    private val sent = mutableListOf<String>()

    /** Runs after the server acted on a request and before it answers. */
    private var before: suspend (turn: Int) -> Unit = {}

    private val platform = TestPlatform()
    private val container = AppContainer(platform)

    /** The container's repository without the wake, so each case decides when the queue runs. */
    private val messages =
        MessageRepository(container.db, container.write, container.session, container.api, platform.clock, platform.outboxScheduler) { }

    private suspend fun signIn() {
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        platform.handler = { request ->
            val envelope = SkeinJson.decodeFromString(Envelope.serializer(), (request.body as TextContent).text)
            val body = SkeinJson.decodeFromJsonElement(SendPayload.serializer(), envelope.d).body.orEmpty()
            sent += "${request.method.value} $body"
            if (request.method == HttpMethod.Patch) {
                held.keys.forEach { held[it] = body }
                before(sent.size)
                answer(
                    HttpStatusCode.OK,
                    OpType.MSG_EDIT,
                    MsgEditResult.serializer(),
                    MsgEditResult(messageId = "srv-1", seq = 1, rev = 2, editedAt = AT),
                )
            } else {
                val known = envelope.id.orEmpty() in held
                if (!known) held[envelope.id.orEmpty()] = body
                before(sent.size)
                answer(
                    if (known) HttpStatusCode.OK else HttpStatusCode.Created,
                    OpType.MSG_SEND,
                    MsgAck.serializer(),
                    MsgAck(
                        clientId = envelope.id.orEmpty(),
                        messageId = "srv-${held.size}",
                        seq = held.size.toLong(),
                        rev = 1,
                        createdAt = AT,
                    ),
                )
            }
        }
    }

    private fun <T> MockRequestHandleScope.answer(
        status: HttpStatusCode,
        op: String,
        serializer: KSerializer<T>,
        value: T,
    ): HttpResponseData = respond(
        content = SkeinJson.encodeToString(Envelope.serializer(), Envelope.of(op, d = SkeinJson.encodeToJsonElement(serializer, value))),
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun shown(localId: String) = container.db.messageQueries.byLocalId(localId).executeAsOne().body

    @Test
    fun `an edit made while the send is in the air is delivered`() = runTest {
        signIn()
        val id = messages.send(CID, "first")
        before = { turn -> if (turn == 1) messages.edit(id, "second") }

        container.sender.drainOnce()

        assertEquals(listOf("POST first", "PATCH second"), sent)
        assertEquals("second", held[id])
        assertEquals("second", shown(id))
        assertFalse(container.outbox.hasQueued())
    }

    @Test
    fun `an edit made after a send whose answer was lost is delivered`() = runTest {
        signIn()
        val id = messages.send(CID, "first")
        before = { turn -> if (turn == 1) throw IOException("connection reset") }
        container.sender.drainOnce()

        messages.edit(id, "second")
        container.outbox.clearBackoff()
        container.sender.drainOnce()

        assertEquals("second", held[id])
        assertEquals("second", shown(id))
        assertFalse(container.outbox.hasQueued())
    }

    @Test
    fun `an edit made before the server saw anything is one plain send`() = runTest {
        signIn()
        val id = messages.send(CID, "first")
        messages.edit(id, "second")

        container.sender.drainOnce()

        assertEquals(listOf("POST second"), sent)
    }

    @Test
    fun `an edit replaced while it is in the air is sent again`() = runTest {
        signIn()
        val id = messages.send(CID, "first")
        container.sender.drainOnce()
        messages.edit(id, "second")
        before = { turn -> if (turn == 2) messages.edit(id, "third") }

        container.sender.drainOnce()

        assertEquals("third", held[id])
        assertFalse(container.outbox.hasQueued())
    }

    @Test
    fun `a pass that runs out of time asks for another`() = runTest {
        signIn()
        messages.send(CID, "one")
        messages.send(CID, "two")
        // The first request takes longer than the pass is allowed, as a large upload does.
        before = { turn -> if (turn == 1) platform.clock.advanceBy(10_000) }

        container.sender.drainOnce(5.seconds)
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { while (container.outbox.hasQueued()) delay(10) }
        }

        assertEquals(listOf("POST one", "POST two"), sent)
    }

    private companion object {
        const val CID = "conv1"
        const val AT = "2026-09-14T10:00:00.000Z"
    }
}
