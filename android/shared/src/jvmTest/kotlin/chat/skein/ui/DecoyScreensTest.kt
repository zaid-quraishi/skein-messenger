package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.data.AppLockVerifyResult
import chat.skein.net.SocketState
import chat.skein.net.WireMessage
import chat.skein.platform.NetworkStatus
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DecoyScreensTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun decoy(platform: TestPlatform = TestPlatform()): AppContainer {
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.messages.applyServerMessages(
            CID,
            (1..3).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    senderId = "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    type = "text",
                    body = "real message $seq",
                    createdAt = "2026-09-22T10:00:0$seq.000Z",
                )
            },
        )
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "group", title = REAL_TITLE, avatarUrl = null, lastSeq = 3, lastRev = 3,
                lastMessageAt = 3_000, preview = null, senderId = null,
                memberCount = 2, minReadSeq = null, minDeliveredSeq = null,
                folderId = null, archivedAt = null, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = 0, pending = 0,
            )
            c.db.userQueries.upsertUser("peer", "bilal", "Bilal", null, null, 0L)
        }
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.boot()
        assertIs<AppLockVerifyResult.Matched>(c.unlock("222222"))
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Decoy } } }
        return c
    }

    @Test
    fun `the decoy's sync thread settles flat on a validated network, with no socket`() = runTest {
        val platform = TestPlatform()
        platform.setNetworkStatus(NetworkStatus.Validated)
        val c = decoy(platform)
        val vm = screens.open(ChatListViewModel(c))

        val state = withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.threadState.first { it != ThreadState.Weaving } } }

        assertEquals(ThreadState.Live, state, "the real app's line goes flat within a second; the decoy's must too")
        assertEquals(SocketState.Disconnected, c.socket.state.value, "and still without a socket")
    }

    @Test
    fun `the decoy's sync thread frays when the phone is offline`() = runTest {
        val platform = TestPlatform()
        platform.setNetworkStatus(NetworkStatus.Offline)
        val c = decoy(platform)
        val vm = screens.open(ChatListViewModel(c))

        val state = withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.threadState.first { it != ThreadState.Weaving } } }

        assertEquals(ThreadState.Frayed, state)
    }

    /**
     * Collects [ConversationViewModel.state] (it is shared only while subscribed) for a real
     * settle, then returns what it rendered.
     */
    private suspend fun renderedBubbles(vm: ConversationViewModel) = withContext(Dispatchers.Default) {
        val collector = launch { vm.state.collect { } }
        delay(SETTLE_MS)
        collector.cancel()
        vm.state.value.bubbles
    }

    @Test
    fun `a conversation screen composed under the decoy renders no rows`() = runTest {
        val c = decoy()
        val vm = screens.open(ConversationViewModel(c, CID))

        val bubbles = renderedBubbles(vm)

        assertEquals(emptyList(), bubbles, "a restored or claimed conversation must never draw real messages in the decoy")
        assertTrue(c.lockState.value == LockState.Decoy)
    }

    @Test
    fun `the same conversation renders its rows in the real session`() = runTest {
        val c = decoy()
        c.relock()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(ConversationViewModel(c, CID))

        val bubbles = renderedBubbles(vm)

        assertTrue(bubbles.isNotEmpty(), "the falsifying control: the guard is the decoy's, not a blanket one")
        assertEquals(REAL_TITLE, vm.state.value.title, "and the real header names the real chat")
        assertTrue(settled(vm.contactCandidates).isNotEmpty(), "and the contact-card picker lists the real contacts")
    }

    @Test
    fun `a conversation screen composed under the decoy names no chat and no contact`() = runTest {
        val c = decoy()
        val vm = screens.open(ConversationViewModel(c, CID))

        renderedBubbles(vm)

        assertEquals(null, vm.state.value.title, "the real chat's name must not head an empty screen")
        assertEquals(emptyList(), settled(vm.contactCandidates), "no real contact in the card picker")
    }

    private suspend fun <T> settled(flow: kotlinx.coroutines.flow.StateFlow<T>): T = withContext(Dispatchers.Default) {
        val collector = launch { flow.collect { } }
        delay(SETTLE_MS)
        collector.cancel()
        flow.value
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv-1"
        const val REAL_TITLE = "Real group"
        const val SETTLE_MS = 600L
    }
}
