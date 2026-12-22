package chat.skein

import chat.skein.net.SocketState
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A session the socket has already replaced never writes its state. A session's handshake
 * failed; before its loop had published that, reconnectNow cancelled it and started another,
 * which set Connecting; then the cancelled loop, past its last suspension point, wrote
 * Disconnected over its successor.
 */
class SocketSessionSupersededTest {

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun install() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun uninstall() {
        ClientLog.sink = { _, _ -> }
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun `a replaced session's late failure leaves its successor's state alone`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        val configs = AtomicInteger()
        platform.handler = { request ->
            // The first session's discovery and handshake fail at once; the second one's
            // discovery waits, as a slow network's does.
            if (request.url.encodedPath.endsWith("/config") && configs.incrementAndGet() > 1) awaitCancellation()
            respondError(HttpStatusCode.NotImplemented)
        }
        val replaced = AtomicBoolean(false)
        ClientLog.sink = { tag, line ->
            if (tag == "SkeinSocket" && line.startsWith("session failed") && replaced.compareAndSet(false, true)) {
                // The first session has failed and not yet said so: replace it now, and let it
                // go on only once its successor is connecting.
                c.socket.reconnectNow()
                val until = System.currentTimeMillis() + WAIT_MS
                while (configs.get() < 2 && System.currentTimeMillis() < until) Thread.sleep(POLL_MS)
            }
        }

        c.socket.connect()
        assertTrue(
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(WAIT_MS) {
                    while (configs.get() < 2) delay(POLL_MS)
                    true
                } ?: false
            },
            "the second session reached its discovery: configs=${configs.get()}",
        )
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(SocketState.Connecting, c.socket.state.value, "the replaced session's failure is not the socket's state")
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 500L
    }
}
