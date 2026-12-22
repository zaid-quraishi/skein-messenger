package chat.skein.outbox

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Sign out" has to stop the queue, and this is the half of that which is testable. */
class SenderStopsOnSignOutTest {

    /** Acks any send, and records every path so "no request was made" is an assertion. */
    private fun TestPlatform.acking(paths: MutableList<String>) {
        handler = { request ->
            paths += request.url.encodedPath
            val sent = (request.body as? TextContent)?.text
            val clientId = sent?.let { SkeinJson.decodeFromString(Envelope.serializer(), it).id }.orEmpty()
            respond(
                content = SkeinJson.encodeToString(
                    Envelope.serializer(),
                    Envelope.of(
                        OpType.MSG_SEND,
                        d = SkeinJson.encodeToJsonElement(
                            MsgAck.serializer(),
                            MsgAck(clientId = clientId, messageId = "srv-1", seq = 1, rev = 1, createdAt = "2026-09-14T10:00:00.000Z"),
                        ),
                    ),
                ),
                status = HttpStatusCode.Created,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
    }

    /**
     * The container's [MessageRepository] with its wake recorded rather than performed
     * (`SeqGapHealTest.quiet`'s arrangement, for the same reason): `send()` otherwise ends in
     * a real `Dispatchers.Default` drain that would race — and here, silently satisfy — the
     * assertion that no request was made.
     */
    private fun AppContainer.quiet(platform: TestPlatform): MessageRepository =
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { }

    @Test
    fun `a stopped drainer attempts nothing and leaves the queue where it is`() = runTest {
        val platform = TestPlatform()
        val paths = mutableListOf<String>()
        platform.acking(paths)
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.quiet(platform).send(CID, "mine")

        c.sender.stop()
        c.sender.drainOnce()

        assertTrue(paths.none { it.endsWith("/messages") }, "a stopped drainer sent the row anyway")
        assertTrue(c.outbox.hasQueued(), "and dropped it from the queue while it was at it")
    }

    /**
     * The other half, and the reason `start()` is not folded into `wake()`: a sign-out stops
     * the drainer for good, and `AppContainer.boot()` — the one path back in after a sign-in —
     * is what puts it back. Every other trigger in the app calls `wake()`, so clearing the
     * flag there would let a WorkManager wake-up a minute after a sign-out restart the queue
     * for an account that has gone.
     */
    @Test
    fun `starting it again drains normally`() = runTest {
        val platform = TestPlatform()
        val paths = mutableListOf<String>()
        platform.acking(paths)
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.quiet(platform).send(CID, "mine")
        c.sender.stop()
        c.sender.drainOnce()

        c.sender.start()
        c.sender.drainOnce()

        assertEquals(1, paths.count { it.endsWith("/messages") }, "the row was sent once, after the restart and not before")
        assertFalse(c.outbox.hasQueued(), "an acked row leaves the queue")
    }

    private companion object {
        const val CID = "conv1"
    }
}
