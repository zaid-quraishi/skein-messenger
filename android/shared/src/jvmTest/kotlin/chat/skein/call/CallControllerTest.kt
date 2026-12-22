package chat.skein.call

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.platform.Clock
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Force relay as the CONTROLLER actually applies it, on both paths.
 *
 * [RelayPolicy.plan] is a pure function proven eleven ways by `RelayPolicyTest`, and
 * [CallMachine] is proven frame by frame by `CallMachineTest`.
 */
class CallControllerTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bus = CallBus()
    private val media = RecordingMedia()

    /**
     * Every request that left the device, `METHOD /path`, in order — the web test's `sent`.
     */
    private val sent = mutableListOf<String>()

    @AfterTest
    fun stop() = scope.cancel()

    /**
     * What `GET /calls/turn-credentials` answers, which is the whole of the policy's input.
     */
    private enum class Turn {
        /** The 503 an undeployed coturn returns: `turnCredentials()` throws, `fetched` is null. */
        Refused,

        /** A 200 that is nonetheless no relay — STUN only tells this device its own address. */
        StunOnly,

        /** Credentials naming a real `turn:` server, with the username and secret to allocate. */
        Real,
    }

    private fun controller(turn: Turn, relayOnly: Boolean = true): CallController {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                request.url.encodedPath.endsWith("/calls/turn-credentials") -> when (turn) {
                    Turn.Refused -> respondError(HttpStatusCode.ServiceUnavailable)
                    Turn.StunOnly -> respond(STUN_ONLY, HttpStatusCode.OK, json)
                    Turn.Real -> respond(REAL_TURN, HttpStatusCode.OK, json)
                }

                else -> respond(PLACED, HttpStatusCode.Created, json)
            }
        }
        return CallController(
            scope = scope,
            api = AppContainer(platform).api,
            bus = bus,
            media = media,
            clock = Clock { NOW_MILLIS },
            me = { "me" },
            ensureMedia = { true },
            relayOnly = { relayOnly },
        )
    }

    /**
     * Put [controller] on the ring surface the way the real one gets there: a frame off the
     * socket bus, folded through [CallMachine].
     */
    private suspend fun ring(controller: CallController) {
        val offer = SocketEvent.CallOffer("7", CALL_ID, "u9", "Asha", "sdp-offer", kind = "voice")
        controller.start()
        withContext(Dispatchers.Default) {
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (controller.state.value !is CallState.IncomingRinging) {
                        bus.emit(offer)
                        delay(POLL_MS)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                fail("timed out waiting for the offer to ring")
            }
        }
    }

    private suspend fun awaitEnded(controller: CallController) {
        awaitUntil("the call to end") { controller.state.value is CallState.Ended }
    }

    private suspend fun awaitUntil(what: String, done: () -> Boolean) {
        withContext(Dispatchers.Default) {
            try {
                withTimeout(AWAIT_TIMEOUT_MS) { while (!done()) delay(POLL_MS) }
            } catch (_: TimeoutCancellationException) {
                fail("timed out waiting for $what; requests so far: $sent")
            }
        }
    }

    @Test
    fun `placing with the switch on and no credentials at all connects nothing and says why`() = runTest {
        val controller = controller(Turn.Refused)

        controller.place(cid = "7", peerName = "Asha")
        awaitEnded(controller)

        /*
         * `0L` and not the ringing id, because on this path there IS no call: the refusal
         * happens before `placeCall`, so the server never minted one. (`relayUnavailable`
         * takes the id as an argument for exactly this reason — reading the controller's own
         * `callId` here would report the PREVIOUS call's, which deliberately survives into
         * `Ended`.)
         */
        assertEquals(CallState.Ended(0L, RelayPolicy.UNAVAILABLE_REASON), controller.state.value)
        assertEquals(0, media.opened.size, "no peer connection may exist; a session opened is a candidate gathered")
        assertEquals(
            listOf(TURN_FETCH),
            sent,
            "nothing but the credential fetch may leave this device — no SDP, and no lifecycle verb either",
        )
    }

    /**
     * The 200 that is still not a relay. This one matters more than the 503: the fetch
     * *worked*, so every "did the network answer" guard is satisfied, and only [RelayPolicy]'s
     * own reading of the URIs stands between the user and a direct call. A controller that
     * treated a successful fetch as permission would pass the case above and fail here.
     */
    @Test
    fun `placing with the switch on over a stun-only answer is refused just the same`() = runTest {
        val controller = controller(Turn.StunOnly)

        controller.place(cid = "7", peerName = "Asha")
        awaitEnded(controller)

        assertEquals(CallState.Ended(0L, RelayPolicy.UNAVAILABLE_REASON), controller.state.value)
        assertEquals(0, media.opened.size, "stun relays nothing, so opening a peer over it is a direct call")
        assertEquals(listOf(TURN_FETCH), sent)
    }

    // --- answer: the answerer's half ----------------------------------------

    @Test
    fun `answering with the switch on and no credentials at all sends the caller nothing`() = runTest {
        val controller = controller(Turn.Refused)
        ring(controller)

        controller.answer()
        awaitEnded(controller)

        // The ringing id, not 0: this call exists, the server minted it, and the surface names
        // it.
        assertEquals(CallState.Ended(CALL_ID, RelayPolicy.UNAVAILABLE_REASON), controller.state.value)
        assertEquals(0, media.opened.size)
        /*
         * The list, again, and here it is load-bearing rather than tidy. The ring expires by
         * the server's own 45 s referee, exactly as it already does when `createAnswer` fails
         * on this handset. A `decline` posted here would be accepted, would fan out, and would
         * tell the caller this reader refused them — which is not what happened.
         */
        assertEquals(
            listOf(TURN_FETCH),
            sent,
            "the far end must learn nothing from us, because nothing was decided about it",
        )
    }

    @Test
    fun `answering with the switch on over a stun-only answer is refused just the same`() = runTest {
        val controller = controller(Turn.StunOnly)
        ring(controller)

        controller.answer()
        awaitEnded(controller)

        assertEquals(CallState.Ended(CALL_ID, RelayPolicy.UNAVAILABLE_REASON), controller.state.value)
        assertEquals(0, media.opened.size)
        assertEquals(listOf(TURN_FETCH), sent)
    }

    // --- and the calls that must still happen -------------------------------

    /**
     * Without these two, every assertion above is satisfied by a controller that refuses every
     * call ever placed — which would pass this file and fail the product. They also pin the
     * half of the decision no state can show: the `relayOnly` boolean crossing the media seam,
     * which is what `AndroidCallMedia` turns into `IceTransportsType.RELAY`.
     */
    @Test
    fun `placing with the switch on and a real relay opens the peer, relay-only`() = runTest {
        val controller = controller(Turn.Real)

        controller.place(cid = "7", peerName = "Asha")
        awaitUntil("the call to ring out") { controller.state.value is CallState.OutgoingRinging }

        assertEquals(CallState.OutgoingRinging(CALL_ID, "7", "Asha", video = false), controller.state.value)
        val ice = assertIs<CallMediaPlatform.IceConfig>(media.opened.singleOrNull(), "exactly one session")
        assertTrue(ice.relayOnly, "the policy the media seam carries to libwebrtc")
        assertEquals(listOf(TURN_FETCH, "POST /api/v1/calls"), sent, "the offer really was placed")
    }

    @Test
    fun `answering with the switch on and a real relay opens the peer and answers the caller`() = runTest {
        val controller = controller(Turn.Real)
        ring(controller)

        controller.answer()
        awaitUntil("the call to go active") { controller.state.value is CallState.Active }

        assertEquals(CallState.Active(CALL_ID, "7", "Asha", NOW_MILLIS, video = false), controller.state.value)
        assertTrue(media.opened.single().relayOnly)
        assertEquals(listOf(TURN_FETCH, "POST /api/v1/calls/$CALL_ID/answer"), sent)
    }

    /**
     * The seam, recorded rather than stubbed: [opened] is the whole assertion the privacy
     * claim rests on, because "no session" is the only observable form of "no candidate was
     * gathered".
     */
    private class RecordingMedia : CallMediaPlatform {
        val opened = mutableListOf<CallMediaPlatform.IceConfig>()

        override fun open(
            ice: CallMediaPlatform.IceConfig,
            video: Boolean,
            onLocalIce: (String) -> Unit,
            onMediaFailed: () -> Unit,
        ): CallMediaPlatform.Session {
            opened += ice
            return Peer()
        }

        /** Succeeds at everything, so a failure below is never this fake's doing. */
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
    }

    private companion object {
        const val CALL_ID = 41L
        const val NOW_MILLIS = 5_000L
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L

        /** The one request the refused paths are allowed to have made. */
        const val TURN_FETCH = "GET /api/v1/calls/turn-credentials"

        const val STUN_ONLY = """{"username":"1780000000:u7","credential":"hmac","ttl":86400,
                                  "uris":["stun:turn.skein.example:3478"]}"""

        const val REAL_TURN = """{"username":"1780000000:u7","credential":"hmac","ttl":86400,
                                  "uris":["stun:turn.skein.example:3478","turn:turn.skein.example:3478?transport=udp"]}"""

        const val PLACED = """{"call_id":41,"state":"ringing"}"""
    }
}
