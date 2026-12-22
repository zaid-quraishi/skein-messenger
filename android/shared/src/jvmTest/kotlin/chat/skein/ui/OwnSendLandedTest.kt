package chat.skein.ui

import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OwnSendLandedTest {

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

    /**
     * Three of mine then two from the peer (the divider at 4, counting 2), and one sticker.
     */
    private suspend fun seeded(request: Boolean = false): Pair<AppContainer, TestPlatform> {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.messages.applyServerMessages(
            CID,
            (1..5).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    clientId = if (seq <= 3) "mine-$seq" else null,
                    senderId = if (seq <= 3) ME else "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    body = "line $seq",
                    createdAt = "2026-09-24T10:00:00.000Z",
                )
            },
        )
        c.write.write {
            c.db.conversationQueries.applyBatchCounters(5L, 5L, 0L, CID)
            c.db.conversationQueries.setLocalReadSeq(3L, CID)
            c.db.stickerQueries.insertPack("p1", "moods", "Moods", 1, null, null, null)
            c.db.stickerQueries.insertSticker("stk-1", "p1", 0, 512, 512, null, 0)
        }
        if (request) {
            c.write.write {
                c.db.conversationQueries.upsertConversation(
                    id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 5, lastRev = 5,
                    lastMessageAt = null, preview = null, senderId = null, memberCount = 2,
                    minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                    disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 1, pending = 0,
                )
            }
        }
        c.chatListOrGate()
        return c to platform
    }

    private suspend fun ConversationViewModel.ready() = withContext(Dispatchers.Default) {
        viewModelScope.launch { state.collect {} }
        withTimeout(AWAIT_MS) { while (unreadMarker.value == null || state.value.bubbles.size < 5) delay(POLL_MS) }
    }

    /** Counts what [ConversationViewModel.scrolledToBottom] emits from now on. */
    private suspend fun ConversationViewModel.countScrolls(): AtomicInteger {
        val scrolls = AtomicInteger()
        withContext(Dispatchers.Default) {
            viewModelScope.launch { scrolledToBottom.collect { scrolls.incrementAndGet() } }
            delay(SETTLE_MS)
        }
        return scrolls
    }

    private suspend fun AppContainer.queued(): Long = write.write { db.outboxQueries.queuedCount().executeAsOne() }

    private suspend fun AppContainer.stickerPayload(): SendPayload = payloadOf("sticker")

    private suspend fun AppContainer.payloadOf(type: String): SendPayload = write.write {
        val row = db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().first { it.type == type }
        SkeinJson.decodeFromString(
            SendPayload.serializer(),
            db.outboxQueries.byClientIdAndOp(row.local_id, "msg.send").executeAsOne().payload,
        )
    }

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(SETTLE_MS) }

    @Test
    fun `a sticker sent while replying carries the reply, uses it up, and lands`() = runTest {
        val (c, _) = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.ready()
        vm.replyTo(vm.state.value.bubbles.first { it.serverId == "srv-4" })
        val scrolls = vm.countScrolls()
        vm.sendSticker("stk-1")
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { while (c.queued() == 0L) delay(POLL_MS) } }
        settle()
        assertEquals("srv-4", c.stickerPayload().parentMessageId, "payload parent")
        assertNull(vm.replyTo.value, "the reply is used up")
        assertNull(vm.unreadMarker.value, "the divider goes")
        assertEquals(1, scrolls.get(), "the list goes to the newest message once")
    }

    @Test
    fun `a poll, a contact and a location land like any send, and a refused one changes nothing`() = runTest {
        val (c, platform) = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.ready()
        val scrolls = vm.countScrolls()

        vm.sendPoll("Where?", listOf("A"), false).join()
        platform.media.location = null
        vm.sendLocation().join()
        settle()
        assertEquals(UnreadMarker(4, 2), vm.unreadMarker.value, "a refused send leaves the divider")
        assertEquals(0, scrolls.get())

        vm.sendPoll("Where?", listOf("A", "B"), false).join()
        settle()
        assertNull(vm.unreadMarker.value, "a poll clears the divider")
        assertEquals(1, scrolls.get())
        vm.sendContact("peer", "peer", "Peer").join()
        platform.media.location = 12.9 to 77.6
        vm.sendLocation().join()
        vm.confirmLocation().join() // the confirm's Send
        settle()
        assertEquals(3, scrolls.get(), "a contact and a location go down too")
    }

    @Test
    fun `a location, a contact and a poll sent while replying carry the reply and use it up`() = runTest {
        val (c, platform) = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.ready()
        val parent = vm.state.value.bubbles.first { it.serverId == "srv-4" }

        vm.replyTo(parent)
        platform.media.location = 12.9 to 77.6
        vm.sendLocation().join()
        vm.confirmLocation().join()
        assertEquals("srv-4", c.payloadOf("location").parentMessageId, "the location's parent")
        assertNull(vm.replyTo.value, "the location used the reply up")

        vm.replyTo(parent)
        vm.sendContact("peer", "peer", "Peer").join()
        assertEquals("srv-4", c.payloadOf("contact").parentMessageId, "the contact's parent")
        assertNull(vm.replyTo.value, "the contact used the reply up")

        vm.replyTo(parent)
        vm.sendPoll("Where?", listOf("A", "B"), false).join()
        assertEquals("srv-4", c.payloadOf("poll").parentMessageId, "the poll's parent")
        assertNull(vm.replyTo.value, "the poll used the reply up")

        val sent = CompletableDeferred<Unit>()
        vm.send("unrelated") { sent.complete(Unit) }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { sent.await() } }
        assertNull(c.payloadOf("text").parentMessageId, "the next text is no reply")
    }

    @Test
    fun `no sticker or GIF goes out in an unanswered request`() = runTest {
        val (c, _) = seeded(request = true)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.ready()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_MS) { while (!vm.state.value.request) delay(POLL_MS) } }
        vm.sendSticker("stk-1")
        vm.sendGif("mine-1")
        settle()
        assertEquals(0L, c.queued(), "nothing is queued in a request")
    }

    @Test
    fun `no sticker goes out during an edit`() = runTest {
        val (c, _) = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.ready()
        vm.beginEdit(vm.state.value.bubbles.first { it.serverId == "srv-3" })
        vm.sendSticker("stk-1")
        settle()
        assertEquals(0L, c.queued(), "an edit carries no media")
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val AWAIT_MS = 5_000L
        const val POLL_MS = 20L
        const val SETTLE_MS = 300L
    }
}
