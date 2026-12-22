package chat.skein.call

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.platform.Clock
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class AppLockCallTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bus = CallBus()
    private val sent = mutableListOf<String>()

    @AfterTest
    fun stop() = scope.cancel()

    private fun controller(locked: Boolean): CallController {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            respondError(HttpStatusCode.InternalServerError)
        }
        return CallController(
            scope = scope,
            api = AppContainer(platform).api,
            bus = bus,
            // Neither test here reaches `answer()`/`place()`, the only callers of `open()` —
            // an offer alone only transitions the state machine, so this fake is never
            // actually invoked and needs no behaviour.
            media = object : CallMediaPlatform {
                override fun open(
                    ice: CallMediaPlatform.IceConfig,
                    video: Boolean,
                    onLocalIce: (String) -> Unit,
                    onMediaFailed: () -> Unit,
                ): CallMediaPlatform.Session = error("not expected to be called in this test")
            },
            clock = Clock { 0L },
            me = { "me" },
            ensureMedia = { true },
            locked = { locked },
        )
    }

    /** Subscribes, emits one offer, and gives the controller real time to act on it. */
    private suspend fun offerTo(c: CallController) = withContext(Dispatchers.Default) {
        c.start()
        withTimeout(10.seconds) { bus.subscribers.first { it > 0 } }
        bus.emit(SocketEvent.CallOffer("cid", 7L, "u9", "Asha", "sdp-offer", kind = "voice"))
        delay(SETTLE_MS)
    }

    @Test
    fun `an offer while locked leaves the controller idle and sends nothing`() = runTest {
        val c = controller(locked = true)

        offerTo(c)

        assertIs<CallState.Idle>(c.state.value, "an offer while locked must not start a ring")
        assertEquals(emptyList(), sent, "no verb — a decline would tell the caller this device chose to refuse them")
    }

    @Test
    fun `the same offer unlocked rings normally`() = runTest {
        val c = controller(locked = false)

        offerTo(c)

        assertIs<CallState.IncomingRinging>(c.state.value, "the falsifying control: the same subscribe-emit-settle does ring")
    }

    /**
     * The container's own wiring: the controller it builds ignores an offer while the app is
     * `Locked` and while a decoy is open — the two states whose full-screen ring would put a
     * caller's name over the lock screen or into the "empty" app — and rings once a real
     * session is open. Driven through `AppContainer.callController` and `callBus`, not a
     * hand-built one.
     */
    @Test
    fun `the container's controller rings for neither Locked nor Decoy, and does for Real`() = runTest {
        suspend fun stateAfterOffer(unlockWith: String?): CallState {
            val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.InternalServerError) } }
            val c = AppContainer(platform)
            try {
                c.session.save(token = "t", userId = "me", deviceId = "d1")
                c.appLock.set("111111")
                c.appLock.setDecoy("222222")
                c.chatListOrGate()
                if (unlockWith != null) {
                    c.unlock(unlockWith)
                    withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it != chat.skein.LockState.Locked } } }
                }
                return withContext(Dispatchers.Default) {
                    val controller = c.callController
                    withTimeout(10.seconds) { c.callBus.subscribers.first { it > 0 } }
                    c.callBus.emit(SocketEvent.CallOffer("cid", 7L, "u9", "Asha", "sdp-offer", kind = "voice"))
                    delay(SETTLE_MS)
                    controller.state.value
                }
            } finally {
                c.appScope.cancel()
            }
        }

        assertIs<CallState.Idle>(stateAfterOffer(unlockWith = null), "Locked: no ring over the lock screen")
        assertIs<CallState.Idle>(stateAfterOffer(unlockWith = "222222"), "Decoy: no ring in the empty app")
        assertIs<CallState.IncomingRinging>(stateAfterOffer(unlockWith = "111111"), "Real: the control that the same offer rings")
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}
