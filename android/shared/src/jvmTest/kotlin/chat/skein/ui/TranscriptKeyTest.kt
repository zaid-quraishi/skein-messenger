package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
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

class TranscriptKeyTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a pending row's key survives its acknowledgement`() = runTest {
        val c = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        val clientId = c.messages.send(CID, "hello")
        val pending = vm.awaitRows { rows -> rows.any { it.bubble.localId == clientId } }.single()
        assertEquals(clientId, pending.key)

        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = "srv-1",
                    clientId = clientId,
                    senderId = ME,
                    seq = 1,
                    rev = 1,
                    body = "hello",
                    createdAt = "2026-09-23T10:00:00.000Z",
                ),
            ),
        )
        val acked = vm.awaitRows { rows -> rows.singleOrNull()?.bubble?.seq == 1L }.single()
        assertEquals(clientId, acked.key, "the ack fills in seq on the same local_id; the key must not move")
    }

    @Test
    fun `an album's key survives a newer member joining`() = runTest {
        val c = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        c.messages.applyServerMessages(CID, (1..4).map { photo(it) })
        val four = vm.awaitRows { rows -> rows.singleOrNull()?.album?.size == 4 }.single()

        c.messages.applyServerMessages(CID, listOf(photo(5)))
        val five = vm.awaitRows { rows -> rows.singleOrNull()?.album?.size == 5 }.single()
        assertEquals(four.key, five.key, "keyed by the oldest member")
        assertEquals("m5", five.bubble.localId, "the newest member leads")
    }

    private fun photo(n: Int) = WireMessage(
        id = "m$n",
        senderId = "peer",
        seq = n.toLong(),
        rev = n.toLong(),
        type = "media",
        createdAt = "2026-09-23T10:00:0$n.000Z",
        attachment = WireAttachment(id = "a$n", kind = "image", mime = "image/jpeg", size = 1_000, width = 400, height = 300),
    )

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    private suspend fun ConversationViewModel.awaitRows(predicate: (List<TranscriptRow>) -> Boolean): List<TranscriptRow> =
        withContext(Dispatchers.Default) {
            val collector = launch { state.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (!predicate(state.value.rows)) delay(POLL_MS)
                    state.value.rows
                }
            } finally {
                collector.cancel()
            }
        }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 20L
    }
}
