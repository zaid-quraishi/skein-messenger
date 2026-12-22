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

class SelectionStateTest {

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
    fun `a selected message deleted remotely leaves the selection`() = runTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.collecting {
            vm.awaitUntil { vm.state.value.bubbles.size == 3 }
            vm.toggleSelect("srv-2")
            vm.awaitUntil { vm.selection.value == setOf("srv-2") }
            c.messages.applyServerMessages(CID, listOf(message(2, deletedAt = "2026-09-24T10:05:00.000Z")))
            vm.awaitUntil { vm.selection.value.isEmpty() }
        }
    }

    @Test
    fun `a pending row cannot be selected`() = runTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.collecting {
            val pending = c.messages.send(CID, "not yet")
            vm.awaitUntil { vm.state.value.bubbles.any { it.localId == pending } }
            vm.toggleSelect(pending)
            settle()
            assertEquals(emptySet(), vm.selection.value)
        }
    }

    @Test
    fun `a system row cannot be selected`() = runTest {
        val c = seeded()
        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = "sys-4",
                    senderId = null,
                    seq = 4,
                    rev = 4,
                    type = "system",
                    body = "{\"k\":\"created\"}",
                    createdAt = "2026-09-24T10:00:04.000Z",
                ),
            ),
        )
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.collecting {
            vm.awaitUntil { vm.state.value.bubbles.any { it.localId == "sys-4" } }
            vm.toggleSelect("sys-4")
            settle()
            assertEquals(emptySet(), vm.selection.value)
        }
    }

    private suspend fun seeded(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.messages.applyServerMessages(CID, (1..3).map { message(it.toLong()) })
        return c
    }

    private fun message(seq: Long, deletedAt: String? = null) = WireMessage(
        id = "srv-$seq",
        senderId = "peer",
        seq = seq,
        rev = if (deletedAt != null) seq + 10 else seq,
        body = if (deletedAt != null) null else "line $seq",
        createdAt = "2026-09-24T10:00:0$seq.000Z",
        deletedAt = deletedAt,
    )

    private suspend fun ConversationViewModel.collecting(block: suspend () -> Unit) = withContext(Dispatchers.Default) {
        val a = launch { state.collect { } }
        val b = launch { selection.collect { } }
        try {
            block()
        } finally {
            a.cancel()
            b.cancel()
        }
    }

    private suspend fun ConversationViewModel.awaitUntil(predicate: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_MS) { while (!predicate()) delay(POLL_MS) }
    }

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(300) }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val AWAIT_MS = 5_000L
        const val POLL_MS = 20L
    }
}
