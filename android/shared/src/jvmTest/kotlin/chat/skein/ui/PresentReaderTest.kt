package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.net.WireMessage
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
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PresentReaderTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val sent = ConcurrentLinkedQueue<String>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun seeded(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            respondError(HttpStatusCode.ServiceUnavailable)
        }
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
                    body = "while you were away $seq",
                    createdAt = "2026-09-22T10:00:0$seq.000Z",
                )
            },
        )
        c.appLock.set("111111")
        return c
    }

    private suspend fun readSeq(c: AppContainer): Long =
        c.write.write { c.db.conversationQueries.byId(CID).executeAsOneOrNull()?.local_read_seq } ?: 0L

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(SETTLE_MS) }

    @Test
    fun `a conversation under the lock screen marks nothing read, types nothing, polls nobody`() = runTest {
        val c = seeded()
        c.chatListOrGate()
        assertEquals(LockState.Locked, c.lockState.value)
        assertTrue(c.foregrounded.value, "seed check: the app is in the foreground, on the lock screen")
        val vm = screens.open(ConversationViewModel(c, CID))
        val before = readSeq(c)

        vm.onRead()
        vm.onTyping(true)
        val poll = c.appScope.launch { vm.pollPresence("peer") }
        settle()
        poll.cancel()

        assertEquals(before, readSeq(c), "nothing may be marked read while nobody has unlocked")
        assertEquals(
            emptyList(),
            sent.filter { it.endsWith("/read") || it.endsWith("/typing") || it.endsWith("/presence") },
            "and nothing may tell the peer anything: $sent",
        )
    }

    @Test
    fun `after a real unlock the same calls read, type and poll`() = runTest {
        val c = seeded()
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.onRead()
        vm.onTyping(true)
        val poll = c.appScope.launch { vm.pollPresence("peer") }
        settle()
        poll.cancel()

        assertEquals(3L, readSeq(c), "the falsifying control: a present reader does mark read")
        assertTrue(sent.any { it.endsWith("/typing") }, "and does post typing: $sent")
        assertTrue(sent.any { it.endsWith("/presence") }, "and does poll presence: $sent")
    }

    private companion object {
        const val ME = "me"
        const val CID = "conv-1"
        const val SETTLE_MS = 500L
    }
}
