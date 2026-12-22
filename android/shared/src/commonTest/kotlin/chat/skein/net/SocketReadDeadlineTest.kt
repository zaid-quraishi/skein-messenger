package chat.skein.net

import io.ktor.websocket.Frame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The read deadline that recovers a half-dead socket.
 *
 * Airplane mode drops the interface without FIN or RST, so the connection is not closed, only
 * silent: `incoming` never completes and the keepalive's writes never throw.
 */
class SocketReadDeadlineTest {

    @Test
    fun `the deadline is half the activity timeout plus the pong grace`() {
        // The keepalive pings every activityTimeout/2, so anything less than that plus the
        // pong grace would fire between two healthy pings and reconnect a live socket.
        assertEquals(90_000L, silenceLimitMs(120_000L), "Reverb's default activity_timeout is 120 s")
        assertEquals(60_000L, silenceLimitMs(60_000L))
        assertTrue(silenceLimitMs(120_000L) > 120_000L / 2, "must outlast one full ping interval")
    }

    @Test
    fun `a session that keeps receiving frames never trips the deadline`() = runTest {
        val limit = silenceLimitMs(120_000L)
        val incoming = Channel<Frame>(Channel.UNLIMITED)

        // One millisecond inside the deadline, repeatedly: the worst case a *healthy* server
        // can produce. Tripping here would mean reconnecting a working socket every 90 seconds
        // forever.
        val server = launch {
            repeat(ROUNDS) {
                delay(limit - 1)
                incoming.send(Frame.Text("""{"event":"pusher:pong"}"""))
            }
        }

        repeat(ROUNDS) { round ->
            val received = receiveWithin(incoming, limit)
            assertNotNull(received, "round $round arrived inside the deadline and must not have expired")
            assertTrue(received.isSuccess, "round $round")
        }
        server.join()
    }

    @Test
    fun `silence past the deadline gives up so the reconnect loop regains control`() = runTest {
        // Nothing is ever sent, and nothing ever closes it. Exactly what the kernel hands the
        // frame loop once the interface is gone.
        val halfDead = Channel<Frame>()

        val received = receiveWithin(halfDead, silenceLimitMs(120_000L))

        assertNull(received, "the frame loop must be handed back control, not blocked forever")
        assertEquals(90_000L, currentTime, "gives up at the deadline, not at TCP's 15-minute retransmission limit")
    }

    @Test
    fun `a peer that hangs up is reported as closed rather than as silence`() = runTest {
        // Distinguishable on purpose: a close is the server saying goodbye and gets its own
        // log line, whereas a null means the deadline fired and nobody said anything.
        val closed = Channel<Frame>().apply { close() }

        val received = receiveWithin(closed, silenceLimitMs(120_000L))

        assertNotNull(received, "a closed channel is not a deadline expiry")
        assertNull(received.getOrNull())
        assertEquals(0L, currentTime, "a closed channel is answered immediately, not after 90 s")
    }

    private companion object {
        const val ROUNDS = 20
    }
}
