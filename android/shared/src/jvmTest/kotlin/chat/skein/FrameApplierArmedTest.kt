package chat.skein

import chat.skein.net.SocketEvent
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FrameApplierArmedTest {

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * The subscribers of the socket's event flow, read by reflection: production keeps no seam
     * for it.
     */
    private fun AppContainer.frameCollectors(): StateFlow<Int> {
        val field = chat.skein.net.SkeinSocket::class.java.getDeclaredField("_events").apply { isAccessible = true }
        return (field.get(socket) as MutableSharedFlow<*>).subscriptionCount
    }

    /**
     * A signed-in device with a DM whose peer has read nothing, and a server that answers once
     * [gate] opens.
     */
    private suspend fun seeded(gate: CompletableDeferred<Unit>): AppContainer {
        val platform = TestPlatform()
        platform.handler = {
            gate.await()
            respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.transaction {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 5, lastRev = 5,
                lastMessageAt = 1_000, preview = "hi", senderId = ME, memberCount = 2,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = 1, membersCanEditInfo = 1, request = 0, pending = 0,
            )
            c.db.participantQueries.upsertRosterMember(CID, ME, "member", 1)
            c.db.participantQueries.upsertRosterMember(CID, PEER, "member", 1)
        }
        return c
    }

    private suspend fun AppContainer.peerRead(): Long =
        write.write { db.participantQueries.peerWatermarks(CID, ME).executeAsOne().last_read_seq }

    private suspend fun until(what: suspend () -> Boolean): Boolean = withContext(Dispatchers.Default) {
        withTimeoutOrNull(WAIT_MS) {
            while (!what()) delay(POLL_MS)
            true
        } ?: false
    }

    @Test
    fun `a receipt that arrives while the cold-start sync runs is applied`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val c = seeded(gate)
        c.appScope.launch { c.boot() }
        // The socket is wanted and the cold-start sync is held at the server: the window.
        assertTrue(until { c.socket.wantedNow }, "the spine reached the socket")

        assertEquals(1, c.frameCollectors().value, "the frames' collector is armed before the socket connects")
        c.socket.deliver(SocketEvent.ReadUpdate(CID, PEER, 5, "2026-09-25T10:00:00.000Z"))
        assertTrue(until { c.peerRead() == 5L }, "the peer's read reaches the tick: ${c.peerRead()}")
        gate.complete(Unit)
    }

    @Test
    fun `a spine whose sync never returns still applies receipts`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val c = seeded(gate)
        val boot = c.appScope.launch { c.boot() }
        assertTrue(until { c.socket.wantedNow }, "the spine reached the socket")
        // The cold-start sync ends without returning, as a hung or cancelled request does.
        boot.cancel()

        c.socket.deliver(SocketEvent.ReadUpdate(CID, PEER, 5, "2026-09-25T10:00:00.000Z"))
        assertTrue(until { c.peerRead() == 5L }, "applied with the spine's tail never run: ${c.peerRead()}")
        gate.complete(Unit)
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val PEER = "peer"
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
