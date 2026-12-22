package chat.skein.ui

import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ThreadAvatarTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun thread(): Pair<ThreadViewModel, AppContainer> {
        val c = runBlocking {
            harness.container(
                listOf(
                    wire(1, body = "the plan"),
                    wire(2, body = "count me in", sender = "priya", parent = "srv-1"),
                    wire(3, body = "same here", sender = "kabir", parent = "srv-1"),
                ),
            ).also { c ->
                c.write.write {
                    c.db.userQueries.upsertUser("priya", "priya", "Priya", PRIYA_PHOTO, null, 0L)
                    c.db.userQueries.upsertUser("kabir", "kabir", "Kabir", KABIR_PHOTO, null, 0L)
                    c.db.blockQueries.upsertBlock("kabir", 1_000L)
                    c.db.conversationQueries.upsertConversation(
                        id = HARNESS_CID, type = "group", title = "Trip", avatarUrl = null, lastSeq = 3, lastRev = 3,
                        lastMessageAt = 1_000, preview = null, senderId = "kabir", memberCount = 4, minReadSeq = 0,
                        minDeliveredSeq = 0, folderId = null, archivedAt = null, disappearSeconds = null, membersCanSend = 1,
                        membersCanEditInfo = 0, request = 0, pending = 0,
                    )
                }
            }
        }
        val root = runBlocking {
            c.write.write {
                c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 10).executeAsList().first { it.body == "the plan" }.local_id
            }
        }
        return screens.open(ThreadViewModel(c, HARNESS_CID, root)) to c
    }

    @Test
    fun `a thread draws each sender's photo and withholds a blocked one`() = runTest {
        val (vm, _) = thread()
        withContext(Dispatchers.Default) {
            vm.viewModelScope.launch { vm.state.collect {} }
            withTimeoutOrNull(WAIT_MS) { while (vm.state.value.bubbles.size < 3 || !vm.state.value.isGroup) delay(POLL_MS) }
        }
        val bubbles = vm.state.value.bubbles.associateBy { it.body }
        assertEquals(PRIYA_PHOTO, bubbles.getValue("count me in").senderAvatarUrl, "Priya's photo, as in the chat")
        assertNull(bubbles.getValue("same here").senderAvatarUrl, "a blocked author's photo is withheld")
    }

    private companion object {
        const val PRIYA_PHOTO = "https://cdn.example/priya.jpg"
        const val KABIR_PHOTO = "https://cdn.example/kabir.jpg"
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
