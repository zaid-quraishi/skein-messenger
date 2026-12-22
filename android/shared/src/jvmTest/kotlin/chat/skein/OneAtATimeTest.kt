package chat.skein

import chat.skein.call.CallBus
import chat.skein.call.CallController
import chat.skein.call.CallMediaPlatform
import chat.skein.call.CallState
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.data.MessageRepository
import chat.skein.data.MessageType
import chat.skein.net.Envelope
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * One case per [kotlinx.coroutines.sync.Mutex] that keeps two callers out of one piece of work.
 * Each fails when its lock is replaced by one that does nothing.
 *
 * Where the lock is held across a request, the server withholds its answer until a second caller
 * has had time to go past the lock. Where it guards a few statements in memory, nothing can be
 * held open, so real threads are released together, many times over.
 */
class OneAtATimeTest {

    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private suspend fun AppContainer.signedIn() = also { it.session.save(token = "t", userId = "me", deviceId = "d1") }

    /** Starts [first], waits until it has [asked], starts [second], and checks that only one asked. */
    private suspend fun overlap(
        asked: AtomicInteger,
        answer: CompletableDeferred<Unit>,
        first: suspend () -> Unit,
        second: suspend () -> Unit,
    ) = withContext(Dispatchers.Default) {
        val a = launch { first() }
        withTimeout(10.seconds) { while (asked.get() == 0) delay(5) }
        val b = launch { second() }
        delay(SETTLE_MS)
        assertEquals(1, asked.get(), "the second caller went ahead while the first was still working")
        answer.complete(Unit)
        a.join()
        b.join()
    }

    @Test
    fun `a second drain of the outbox waits for the one that is running`() = runTest {
        val asked = AtomicInteger()
        val answer = CompletableDeferred<Unit>()
        val platform = TestPlatform()
        platform.handler = { request ->
            asked.incrementAndGet()
            answer.await()
            val id = SkeinJson.decodeFromString(Envelope.serializer(), (request.body as TextContent).text).id.orEmpty()
            val ack = MsgAck(clientId = id, messageId = "srv-$id", seq = 1, rev = 1, createdAt = AT)
            respond(
                SkeinJson.encodeToString(
                    Envelope.serializer(),
                    Envelope.of(OpType.MSG_SEND, d = SkeinJson.encodeToJsonElement(MsgAck.serializer(), ack)),
                ),
                HttpStatusCode.Created,
                json,
            )
        }
        val c = AppContainer(platform).signedIn()
        val messages = MessageRepository(c.db, c.write, c.session, c.api, platform.clock, platform.outboxScheduler) { }
        messages.send("conv1", "one")

        overlap(asked, answer, first = { c.sender.drainOnce() }, second = {
            // Another conversation, so nothing but the lock keeps this pass from sending it now.
            messages.send("conv2", "two")
            c.sender.drainOnce()
        })

        assertEquals(2, asked.get())
    }

    @Test
    fun `a story image wanted twice is downloaded once`() = runTest {
        val asked = AtomicInteger()
        val answer = CompletableDeferred<Unit>()
        val platform = TestPlatform()
        platform.handler = {
            asked.incrementAndGet()
            answer.await()
            respond(BYTES, HttpStatusCode.OK)
        }
        val c = AppContainer(platform).signedIn()

        overlap(asked, answer, first = { assertNotNull(c.stories.pathFor(1)) }, second = { assertNotNull(c.stories.pathFor(1)) })

        assertEquals(1, asked.get(), "the second caller found the file the first one wrote")
    }

    @Test
    fun `tapping call twice places one call`() = runTest {
        val asked = AtomicInteger()
        val answer = CompletableDeferred<Unit>()
        val placed = AtomicInteger()
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/calls/turn-credentials")) {
                asked.incrementAndGet()
                answer.await()
                respond("""{"username":"u","credential":"c","ttl":60,"uris":["turn:relay.example:3478"]}""", HttpStatusCode.OK, json)
            } else {
                placed.incrementAndGet()
                respond("""{"call_id":41,"state":"ringing"}""", HttpStatusCode.Created, json)
            }
        }
        val opened = AtomicInteger()
        val scope = CoroutineScope(Dispatchers.Default)
        val calls = CallController(
            scope = scope,
            api = AppContainer(platform).signedIn().api,
            bus = CallBus(),
            media = CountingMedia(opened),
            clock = platform.clock,
            me = { "me" },
            ensureMedia = { true },
            relayOnly = { false },
        )

        overlap(asked, answer, first = { calls.place("7", "Asha") }, second = { calls.place("7", "Asha") })
        withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { while (calls.state.value !is CallState.OutgoingRinging) delay(5) }
            delay(SETTLE_MS)
        }
        scope.cancel()

        assertEquals(1, opened.get(), "one microphone session")
        assertEquals(1, placed.get(), "one call on the server")
    }

    @Test
    fun `one sticker wanted by many cells at once is downloaded once`() = runTest {
        val downloads = ConcurrentHashMap<String, AtomicInteger>()
        val platform = TestPlatform()
        platform.handler = { request ->
            downloads.getOrPut(request.url.encodedPath) { AtomicInteger() }.incrementAndGet()
            delay(HOLD_MS)
            respond(BYTES, HttpStatusCode.OK)
        }
        val c = AppContainer(platform).signedIn()

        together { round -> assertNotNull(c.stickers.pathFor("s$round")) }

        assertEquals(ROUNDS, downloads.size)
        assertTrue(downloads.values.all { it.get() == 1 }, "downloaded more than once: ${downloads.filterValues { it.get() > 1 }}")
    }

    @Test
    fun `one attachment wanted by a bubble and the viewer at once is downloaded once`() = runTest {
        val downloads = ConcurrentHashMap<String, AtomicInteger>()
        val platform = TestPlatform()
        platform.handler = { request ->
            downloads.getOrPut(request.url.encodedPath) { AtomicInteger() }.incrementAndGet()
            delay(HOLD_MS)
            respond(BYTES, HttpStatusCode.OK)
        }
        val c = AppContainer(platform).signedIn()
        c.messages.applyServerMessages(
            "conv1",
            List(ROUNDS) { round ->
                WireMessage(
                    id = "srv-$round",
                    senderId = "peer",
                    seq = round + 1L,
                    rev = round + 1L,
                    type = MessageType.MEDIA,
                    createdAt = AT,
                    attachment = WireAttachment("att-$round", AttachmentKind.IMAGE, "image/webp", 32, 8, 6, null, "LKO2?U%2Tw=w"),
                )
            },
        )

        together { round -> assertEquals(AttachmentState.HELD, c.attachments.download("srv-$round")) }

        assertEquals(ROUNDS, downloads.size)
        assertTrue(downloads.values.all { it.get() == 1 }, "downloaded more than once: ${downloads.filterValues { it.get() > 1 }}")
    }

    /** [CALLERS] real threads leave the barrier together, [ROUNDS] times. */
    private suspend fun together(work: suspend (round: Int) -> Unit) = withContext(Dispatchers.IO) {
        repeat(ROUNDS) { round ->
            val barrier = CyclicBarrier(CALLERS)
            List(CALLERS) {
                async {
                    barrier.await()
                    work(round)
                }
            }.awaitAll()
        }
    }

    private class CountingMedia(private val opened: AtomicInteger) : CallMediaPlatform {
        override fun open(
            ice: CallMediaPlatform.IceConfig,
            video: Boolean,
            onLocalIce: (String) -> Unit,
            onMediaFailed: () -> Unit,
        ): CallMediaPlatform.Session {
            opened.incrementAndGet()
            return Peer()
        }
    }

    private class Peer : CallMediaPlatform.Session {
        override suspend fun createOffer(): String = "sdp-offer"

        override suspend fun createAnswer(remoteOfferSdp: String): String = "sdp-answer"

        override suspend fun applyAnswer(remoteAnswerSdp: String) = Unit

        override suspend fun addRemoteIce(candidate: String) = Unit

        override fun setMuted(muted: Boolean) = Unit

        override fun setSpeaker(on: Boolean) = Unit

        override fun setCameraEnabled(on: Boolean) = Unit

        override fun switchCamera() = Unit

        override fun close() = Unit
    }

    private companion object {
        const val AT = "2026-08-09T10:00:00.000Z"
        const val SETTLE_MS = 300L
        const val HOLD_MS = 100L
        const val ROUNDS = 40
        const val CALLERS = 8
        val BYTES = ByteArray(32) { it.toByte() }
    }
}
