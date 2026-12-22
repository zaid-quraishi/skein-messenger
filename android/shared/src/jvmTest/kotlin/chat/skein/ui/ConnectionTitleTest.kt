package chat.skein.ui

import chat.skein.net.SocketState
import chat.skein.platform.NetworkStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConnectionTitleTest {

    @Test
    fun `frayed waits for the network at once`() {
        assertEquals(ConnectionTitle.Waiting, connectionTitle(ThreadState.Frayed, sinceMillis = 0))
    }

    @Test
    fun `a socket the lost network ended waits for the network`() {
        for (socket in listOf(SocketState.Disconnected, SocketState.Connecting)) {
            assertEquals(
                ConnectionTitle.Waiting,
                connectionTitle(threadStateOf(socket, NetworkStatus.Offline, isDecoy = false), sinceMillis = 0),
            )
        }
    }

    @Test
    fun `weaving says Connecting only after a second and a half`() {
        assertNull(connectionTitle(ThreadState.Weaving, sinceMillis = 1_000))
        assertEquals(ConnectionTitle.Connecting, connectionTitle(ThreadState.Weaving, sinceMillis = 2_000))
    }

    @Test
    fun `live says nothing`() {
        assertNull(connectionTitle(ThreadState.Live, sinceMillis = 60_000))
    }

    @Test
    fun `the decoy on a validated network says nothing`() {
        val state = threadStateOf(SocketState.Disconnected, NetworkStatus.Validated, isDecoy = true)
        assertEquals(ThreadState.Live, state)
        assertNull(connectionTitle(state, sinceMillis = 60_000))
    }
}
