package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.MessageRepository
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertNull

class UnreadMarkerTest {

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

    @Test
    fun `three of mine and then two from the peer give the peer's first seq and a count of 2`() = runTest {
        val c = seeded(mine = 3, theirs = 2)
        val vm = screens.open(ConversationViewModel(c, CID))
        assertEquals(UnreadMarker(firstUnreadSeq = 4, count = 2), vm.awaitMarker())
    }

    @Test
    fun `onRead before the marker's read cannot erase it`() = runTest {
        val c = seeded(mine = 3, theirs = 2)
        val gate = CompletableDeferred<Unit>()
        val vm = screens.open(
            ConversationViewModel(c, CID, markerSource = {
                gate.await()
                readUnreadMarker(c, CID)
            }),
        )
        vm.onRead()
        settle()
        gate.complete(Unit)
        assertEquals(UnreadMarker(4, 2), vm.awaitMarker(), "the read waited for the snapshot")
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_MS) { while (readSeq(c) != 5L) delay(POLL_MS) }
        }
        assertEquals(UnreadMarker(4, 2), vm.unreadMarker.value, "and the marker does not shrink after onRead")
    }

    @Test
    fun `80 unread seed the window's ceiling like a jump`() = runTest {
        val c = seeded(mine = 1, theirs = 80)
        val vm = screens.open(ConversationViewModel(c, CID))
        val marker = vm.awaitMarker()
        assertEquals(UnreadMarker(2, 80), marker)
        assertEquals(marker.firstUnreadSeq + 30, vm.windowCeiling)
    }

    @Test
    fun `a send clears the marker`() = runTest {
        val c = seeded(mine = 3, theirs = 2)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitMarker()
        val sent = CompletableDeferred<Unit>()
        vm.send("hello") { sent.complete(Unit) }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { sent.await() } }
        assertNull(vm.unreadMarker.value)
    }

    @Test
    fun `a send from a window opened at the divider releases it, and the reply is the newest row`() = runTest {
        val c = seeded(mine = 50, theirs = 150)
        val vm = screens.open(ConversationViewModel(c, CID))
        val marker = vm.awaitMarker()
        assertEquals(81L, marker.firstUnreadSeq + 30)
        assertEquals(81L, vm.windowCeiling, "the opening window")
        vm.sendAndAwait("my own reply")
        assertEquals(MessageRepository.NO_CEILING, vm.windowCeiling, "the send released the window")
        vm.awaitNewest("my own reply")
    }

    @Test
    fun `a read marker never comes with rows from outside the seeded window`() = runTest {
        val c = seeded(mine = 1, theirs = 150)
        val gate = CompletableDeferred<Unit>()
        val vm = screens.open(
            ConversationViewModel(c, CID, markerSource = {
                gate.await()
                readUnreadMarker(c, CID)
            }),
        )
        val wrong = java.util.concurrent.ConcurrentLinkedQueue<String>()
        withContext(Dispatchers.Default) {
            val watch = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
                vm.state.collect { ui ->
                    val newest = ui.bubbles.firstOrNull()?.seq ?: return@collect
                    if (ui.markerRead && (!ui.windowed || newest > SEEDED_CEILING)) {
                        wrong += "markerRead with newest $newest, windowed=${ui.windowed}, ${ui.bubbles.size} rows"
                    }
                }
            }
            delay(1_000) // the first page, had it been let run
            gate.complete(Unit)
            delay(1_000)
            watch.cancel()
        }
        assertEquals(emptyList(), wrong.toList())
        assertEquals(SEEDED_CEILING, vm.windowCeiling)
    }

    @Test
    fun `a send after a jump releases the window, and the reply is the newest row`() = runTest {
        val c = seeded(mine = 190, theirs = 10)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitMarker()
        vm.jumpToSeq(5)
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { while (vm.windowCeiling != 35L) delay(POLL_MS) } }
        vm.sendAndAwait("my own reply")
        assertEquals(MessageRepository.NO_CEILING, vm.windowCeiling, "the send released the window")
        vm.awaitNewest("my own reply")
    }

    private suspend fun ConversationViewModel.sendAndAwait(text: String) {
        val sent = CompletableDeferred<Unit>()
        send(text) { sent.complete(Unit) }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { sent.await() } }
    }

    /**
     * Collects [ConversationViewModel.state] (it runs only while watched) until [body] is the
     * newest bubble.
     */
    private suspend fun ConversationViewModel.awaitNewest(body: String) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_MS) { state.first { it.bubbles.firstOrNull()?.body == body } }
    }

    private suspend fun seeded(mine: Int, theirs: Int): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        val total = mine + theirs
        c.messages.applyServerMessages(
            CID,
            (1..total).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    clientId = if (seq <= mine) "mine-$seq" else null,
                    senderId = if (seq <= mine) ME else "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    body = "line $seq",
                    createdAt = "2026-09-24T10:00:00.000Z",
                )
            },
        )
        c.write.write {
            c.db.conversationQueries.applyBatchCounters(total.toLong(), total.toLong(), 0L, CID)
            c.db.conversationQueries.setLocalReadSeq(mine.toLong(), CID)
        }
        c.chatListOrGate()
        return c
    }

    private suspend fun ConversationViewModel.awaitMarker(): UnreadMarker = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_MS) {
            while (unreadMarker.value == null) delay(POLL_MS)
            requireNotNull(unreadMarker.value)
        }
    }

    private suspend fun readSeq(c: AppContainer): Long =
        c.write.write { c.db.conversationQueries.byId(CID).executeAsOneOrNull()?.local_read_seq } ?: 0L

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(300) }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val AWAIT_MS = 5_000L
        const val POLL_MS = 20L

        /** One of mine then 150 unread: the first unread is 2, and the window's ceiling 2 + 30. */
        const val SEEDED_CEILING = 32L
    }
}
