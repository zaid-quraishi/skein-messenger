package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.net.FrameType
import chat.skein.net.SocketEvent
import chat.skein.net.WireMessage
import chat.skein.net.decodeFrame
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConvChangedFrameTest {

    private val booted = mutableListOf<AppContainer>()
    private val sent = ConcurrentLinkedQueue<String>()

    /** What the scripted server answers `/sync` with. */
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""

    @AfterTest
    fun tearDown() = booted.forEach { it.appScope.cancel() }

    private fun harness(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            sent += "${request.method.value} $path"
            val body = when {
                path.endsWith("/participants") ->
                    """{"participants":[{"user_id":"7","role":"admin"},{"user_id":"me","role":"member"}],
                        "users":[{"id":"7","username":"ravi","display_name":"Ravi"}]}"""

                path.endsWith("/conversations") && request.method == HttpMethod.Get ->
                    """{"conversations":[],"users":[],"removed":[],"badge":0}"""

                path.endsWith("/sync") -> syncBody

                else -> "{}"
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        return AppContainer(platform).also { booted += it }
    }

    private fun deltaCalls() = sent.count { it == "GET /api/v1/conversations" || it.startsWith("GET /api/v1/conversations?") }

    private suspend fun awaitTrue(ms: Long, check: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(ms) {
            while (!check()) delay(20)
        }
    }

    @Test
    fun `the frame parses with an empty object and is in the known vocabulary`() {
        assertTrue(FrameType.CONV_CHANGED in FrameType.KNOWN, "a constant missing from KNOWN is dropped before it is parsed")
        assertEquals(SocketEvent.ConvChanged("91"), decodeFrame(FrameType.CONV_CHANGED, JsonObject(emptyMap()), "91"))
        assertEquals(null, decodeFrame(FrameType.CONV_CHANGED, JsonObject(emptyMap()), null), "no cid, no event")
    }

    @Test
    fun `three frames in a burst cause one or two delta pulls, never three`() = runTest {
        val c = harness()
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        repeat(3) { c.applier.apply(SocketEvent.ConvChanged("91")) }
        awaitTrue(3_000) { deltaCalls() >= 1 }
        // The jitter is at most a second per run; two runs fit in this window.
        withContext(Dispatchers.Default) { delay(2_500) }

        val pulls = deltaCalls()
        assertTrue(pulls in 1..2, "coalesced: one run and at most one queued, got $pulls: $sent")
    }

    @Test
    fun `a message into a request pulls the delta`() = runTest {
        val c = harness()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent("r1", "dm")
            c.db.conversationQueries.upsertConversation(
                id = "r1", type = "dm", title = null, avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = null, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 1, pending = 0,
            )
        }

        c.applier.apply(SocketEvent.MsgNew("r1", wire(1, sender = "stranger", type = "text", body = "hi")))
        awaitTrue(3_000) { deltaCalls() >= 1 }

        assertEquals(1, deltaCalls(), "R6: the request row learns it was accepted elsewhere: $sent")
    }

    @Test
    fun `a system line naming an unknown user fetches the roster once`() = runTest {
        val c = harness()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write { c.db.conversationQueries.insertStubIfAbsent("g1", "group") }

        c.applier.apply(
            SocketEvent.MsgNew("g1", wire(1, sender = null, type = "system", body = """{"k":"title_changed","a":7,"v":"New name"}""")),
        )

        assertEquals(1, sent.count { it.endsWith("/conversations/g1/participants") }, "one roster fetch: $sent")
        assertEquals("Ravi", c.write.write { c.db.userQueries.byId("7").executeAsOneOrNull()?.display_name }, "the actor is named now")

        // Known now: a second line by the same actor fetches nothing.
        c.applier.apply(
            SocketEvent.MsgNew("g1", wire(2, sender = null, type = "system", body = """{"k":"title_changed","a":7,"v":"Newer"}""")),
        )
        assertEquals(1, sent.count { it.endsWith("/conversations/g1/participants") })
    }

    @Test
    fun `a synced system line naming an unknown user fetches the roster once`() = runTest {
        val c = harness()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write { c.db.conversationQueries.insertStubIfAbsent("g1", "group") }
        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"g1","last_rev":1,"last_seq":1,"has_more":false,
              "messages":[{"id":"srv-1","sender_id":null,"seq":1,"rev":1,"type":"system",
                           "body":"{\"k\":\"title_changed\",\"a\":7,\"v\":\"New name\"}","created_at":"2026-09-23T10:00:01.000Z"}]}]}}
        """.trimIndent()

        c.syncEngine.syncConversation("g1")

        assertEquals(1, sent.count { it.endsWith("/conversations/g1/participants") }, "one roster fetch: $sent")
        assertEquals("Ravi", c.write.write { c.db.userQueries.byId("7").executeAsOneOrNull()?.display_name }, "the actor is named now")
    }

    private fun wire(seq: Long, sender: String?, type: String, body: String) = WireMessage(
        id = "srv-$seq",
        senderId = sender,
        seq = seq,
        rev = seq,
        type = type,
        body = body,
        createdAt = "2026-09-23T10:00:0$seq.000Z",
    )
}
