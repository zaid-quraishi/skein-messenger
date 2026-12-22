package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import kotlin.test.assertNotEquals

class JumpInPlaceTest {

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
    fun `a held target inside the window leaves the ceiling alone`() = runTest {
        val c = seeded(total = 20)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitBubbles(20)
        val before = vm.windowCeiling
        vm.jumpToSeq(10)
        assertEquals(10L, vm.awaitJump().seq)
        assertEquals(before, vm.windowCeiling, "the row is already on the page")
    }

    @Test
    fun `a held target outside the window seeds the ceiling`() = runTest {
        val c = seeded(total = 200)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitBubbles(60)
        vm.jumpToSeq(20)
        assertEquals(20L, vm.awaitJump().seq)
        assertEquals(20L + 30, vm.windowCeiling)
    }

    @Test
    fun `a target that is not held drains, then emits`() = runTest {
        lateinit var c: AppContainer
        c = seeded(total = 5) {
            // The drain's request: the parent lands in the store while sync runs.
            c.messages.applyServerMessages(CID, listOf(message(3_000, "late parent")))
        }
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitBubbles(5)
        vm.jumpToServerId("srv-3000")
        assertEquals(3_000L, vm.awaitJump().seq)
    }

    @Test
    fun `the same target twice gives two requests`() = runTest {
        val c = seeded(total = 20)
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.awaitBubbles(20)
        vm.jumpToServerId("srv-7")
        val first = vm.awaitJump()
        vm.jumpToServerId("srv-7")
        val second = withContext(Dispatchers.Default) {
            withTimeout(AWAIT_MS) {
                while (vm.jump.value == first) delay(POLL_MS)
                requireNotNull(vm.jump.value)
            }
        }
        assertEquals(first.seq, second.seq)
        assertNotEquals(first.nonce, second.nonce)
    }

    private suspend fun seeded(total: Int, onRequest: suspend () -> Unit = {}): AppContainer {
        val platform = TestPlatform()
        platform.handler = {
            onRequest()
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.messages.applyServerMessages(CID, (1..total).map { message(it.toLong(), "line $it") })
        return c
    }

    private fun message(seq: Long, body: String) = WireMessage(
        id = "srv-$seq",
        senderId = "peer",
        seq = seq,
        rev = seq,
        body = body,
        createdAt = "2026-09-24T10:00:00.000Z",
    )

    private suspend fun ConversationViewModel.awaitBubbles(count: Int) = withContext(Dispatchers.Default) {
        val collector = launch { state.collect { } }
        try {
            withTimeout(AWAIT_MS) { while (state.value.bubbles.size < count) delay(POLL_MS) }
        } finally {
            collector.cancel()
        }
    }

    private suspend fun ConversationViewModel.awaitJump(): JumpRequest = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_MS) {
            while (jump.value == null) delay(POLL_MS)
            requireNotNull(jump.value)
        }
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val AWAIT_MS = 5_000L
        const val POLL_MS = 20L
    }
}
