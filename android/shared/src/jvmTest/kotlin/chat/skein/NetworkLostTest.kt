package chat.skein

import chat.skein.net.SocketState
import chat.skein.platform.NetworkStatus
import chat.skein.platform.TestPlatform
import chat.skein.ui.ThreadState
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class NetworkLostTest {

    private val booted = mutableListOf<AppContainer>()

    /**
     * Session attempts: each one starts with the `/config` discovery, which the engine holds
     * open.
     */
    private val attempts = AtomicInteger()

    /** The socket's own lines, for a failure message. */
    private val log = java.util.Collections.synchronizedList(mutableListOf<String>())

    @BeforeTest
    fun install() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun uninstall() {
        booted.forEach { it.appScope.cancel() }
        ClientLog.sink = { _, _ -> }
        Dispatchers.resetMain()
    }

    private suspend fun until(what: () -> Boolean): Boolean = withContext(Dispatchers.Default) {
        withTimeoutOrNull(WITHIN_MS) {
            while (!what()) delay(POLL_MS)
            true
        } ?: false
    }

    @Test
    fun `losing the network ends a subscribed socket and the thread frays at once`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        ClientLog.sink = { tag, line -> if (tag == "SkeinSocket") log += "${System.nanoTime() / 1_000_000}: $line" }
        c.appScope.launch { c.socket.state.collect { log += "${System.nanoTime() / 1_000_000}: state $it" } }
        log += "boot"
        c.boot()
        log += "booted"
        // Each attempt now waits in its discovery (a 15 s deadline), so nothing moves the
        // state but the test: the fake engine opens no socket, so the test stands in for a
        // live session.
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/config")) {
                attempts.incrementAndGet()
                awaitCancellation()
            }
            respondError(HttpStatusCode.NotImplemented)
        }
        log += "reconnectNow"
        c.socket.reconnectNow()
        assertTrue(
            until { attempts.get() >= 1 && c.socket.state.value == SocketState.Connecting },
            "an attempt is waiting: attempts=${attempts.get()} state=${c.socket.state.value} wanted=${c.socket.wantedNow} log=$log",
        )
        c.appScope.launch { c.threadState.collect {} }
        c.socket.enterStateForTest(SocketState.Subscribed)
        assertTrue(until { c.threadState.value == ThreadState.Live }, "live first: ${c.threadState.value}")

        platform.setNetworkStatus(NetworkStatus.Offline)

        assertTrue(until { c.threadState.value == ThreadState.Frayed }, "frayed at once, not at a read deadline: ${c.threadState.value}")
        assertNotEquals(SocketState.Subscribed, c.socket.state.value, "the dead session is over")

        // Validated again, past the 2 s debounce: the socket is not Subscribed, so it
        // reconnects.
        val before = attempts.get()
        platform.clock.advanceBy(VALIDATED_GAP_MS)
        platform.setNetworkStatus(NetworkStatus.Validated)
        assertTrue(until { attempts.get() > before }, "a new session starts: ${attempts.get()} after $before")
        assertEquals(true, c.socket.wantedNow, "the socket is still wanted")
    }

    private companion object {
        /**
         * A bound for a failure, not a pace (the round-2 flake hunt: 1 s ran short once under
         * load). Still far inside what it guards: the old socket stayed Subscribed, and the
         * header Live, until a 45 to 90 s read deadline, and in this rig, with no real socket,
         * forever.
         */
        const val WITHIN_MS = 10_000L
        const val POLL_MS = 10L
        const val VALIDATED_GAP_MS = 3_000L
    }
}
