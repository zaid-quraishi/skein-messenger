package chat.skein.net

import chat.skein.data.LocalStore
import chat.skein.data.SessionStore
import chat.skein.data.TransactionRunner
import chat.skein.db.SkeinDb
import chat.skein.platform.Clock
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkeinSocketAuthTest {

    private fun harness(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): Pair<SkeinSocket, SessionStore> {
        val platform = TestPlatform()
        platform.handler = handler
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        val endpoints = SkeinEndpoints()
        val http = buildHttpClient(platform.httpEngine(), session)
        val socket = SkeinSocket(
            scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            client = http,
            api = SkeinApi(http, endpoints),
            endpoints = endpoints,
            session = session,
            clock = Clock { 0L },
            onUnauthenticated = { session.clear() },
        )
        return socket to session
    }

    private fun harness(status: HttpStatusCode): Pair<SkeinSocket, SessionStore> = harness { respondError(status) }

    @Test
    fun `a 401 from channel authorisation ends the session`() = runTest {
        val (socket, session) = harness(HttpStatusCode.Unauthorized)
        session.save(token = "t", userId = "me", deviceId = "d1")

        val auth = socket.authoriseOrEndSession("socket-1", "presence-user.me")

        assertNull(auth, "a failed authorisation must not hand back a subscribe frame to send")
        assertNull(session.peek(), "a 401 must end the session — the same rule SyncEngine401Test proves for the REST calls")
    }

    /**
     * The falsifying control: an ordinary server error must NOT end the session — it is
     * transient, and the reconnect loop's own backoff is the correct response to it.
     */
    @Test
    fun `a 500 from channel authorisation leaves the session alone`() = runTest {
        val (socket, session) = harness(HttpStatusCode.InternalServerError)
        session.save(token = "t", userId = "me", deviceId = "d1")

        val auth = socket.authoriseOrEndSession("socket-1", "presence-user.me")

        assertNull(auth)
        assertEquals("me", session.peek()?.userId, "a transient failure must not be treated as a 401")
    }

    /**
     * `SkeinApi.authoriseChannel` must hand back the WHOLE answer, not just `auth` — a
     * presence-prefixed channel's response carries `channel_data`, and [subscribeFrame] cannot
     * forward what [authoriseOrEndSession] never returned. Before this fix
     * `BroadcastAuthResponse` had no `channelData` field at all and `authoriseChannel`'s
     * return type was a bare `String`, so this did not compile.
     */
    @Test
    fun `a presence channel's auth answer carries channel_data through to the caller`() = runTest {
        val (socket, session) = harness {
            respond(
                """{"auth":"key:sig","channel_data":"{\"user_id\":\"u9:d3\"}"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        session.save(token = "t", userId = "9", deviceId = "3")

        val auth = socket.authoriseOrEndSession("socket-1", "presence-user.9")

        assertNotNull(auth, "a 200 must hand back a usable subscribe frame")
        assertEquals("key:sig", auth.auth)
        assertEquals("""{"user_id":"u9:d3"}""", auth.channelData)
    }

    /**
     * The falsifying control for the case above: a `private-` channel's answer carries no
     * `channel_data` key at all, and that must come through as `null`, not `"null"` or `""`.
     */
    @Test
    fun `a channel_data-less auth answer decodes to a null channelData`() = runTest {
        val (socket, session) = harness {
            respond(
                """{"auth":"key:sig"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        session.save(token = "t", userId = "9", deviceId = "3")

        val auth = socket.authoriseOrEndSession("socket-1", "private-user.9")

        assertNotNull(auth)
        assertNull(auth.channelData)
    }

    /**
     * The user channel stays `private-`; only the device channel switches to `presence-`.
     * `FanOutMessage`/`FanOutPin`/`FanOutPoll`/`FanOutReaction` (`server/app/Jobs/`) publish
     * `msg.new`/`pin.changed`/`poll.changed`/`reaction.changed` to `'private-user.'.$id` ONLY
     * — grepped directly, never dual-fired the way the eight revocation-related event classes
     * are — so subscribing this client under `presence-user.{id}` instead would be a DIFFERENT
     * channel to Reverb's router: every message, pin, poll and reaction would stop arriving in
     * real time. `web/src/protocol/socket.ts`'s `authorise()` made exactly this call for
     * exactly this reason (its own docblock); this is the same rule on Android.
     */
    @Test
    fun `only the device channel switches to presence, the user channel stays private`() {
        assertEquals(
            listOf("private-user.42", "presence-device.7"),
            presenceChannels(userId = "42", deviceId = "7").toList(),
            "the user channel must stay private-: FanOutMessage/FanOutPin/FanOutPoll/FanOutReaction " +
                "publish msg.new/pin.changed/poll.changed/reaction.changed to private-user.{id} only, " +
                "never presence-user.{id} — switching it stops real-time delivery entirely",
        )
    }

    @Test
    fun `the subscribe frame forwards channel_data verbatim when the auth answer carries one`() {
        val frame = subscribeFrame("presence-user.9", BroadcastAuthResponse(auth = "key:sig", channelData = """{"user_id":"u9:d3"}"""))
        val data = frame["data"]!!.jsonObject

        assertEquals("presence-user.9", data["channel"]?.jsonPrimitive?.content)
        assertEquals("key:sig", data["auth"]?.jsonPrimitive?.content)
        assertEquals("""{"user_id":"u9:d3"}""", data["channel_data"]?.jsonPrimitive?.content)
    }

    /**
     * The regression fence for the private-channel shape: no `channel_data` key at all when
     * the auth answer carried none — not a JSON `null`, which a strict server-side parser
     * could refuse the same way `explicitNulls` distinguishes an absent key from one.
     */
    @Test
    fun `the subscribe frame omits channel_data entirely when the auth answer carries none`() {
        val frame = subscribeFrame("private-user.9", BroadcastAuthResponse(auth = "key:sig", channelData = null))
        val data = frame["data"]!!.jsonObject

        assertFalse("channel_data" in data, "an omitted key, not an explicit null: $data")
        assertTrue("channel" in data && "auth" in data)
    }
}
