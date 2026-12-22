package chat.skein.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ThreadNamesComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    /** A root from the peer, then a reply from Priya and one from Kabir. */
    private fun thread(group: Boolean): Pair<ThreadViewModel, AppContainer> {
        val c = runBlocking {
            harness.container(
                listOf(
                    wire(1, body = "the plan"),
                    wire(2, body = "count me in", sender = "priya", parent = "srv-1"),
                    wire(3, body = "same here", sender = "kabir", parent = "srv-1"),
                ),
            ).also { c ->
                c.write.write {
                    c.db.userQueries.upsertUser("priya", "priya", "Priya", null, null, 0L)
                    c.db.userQueries.upsertUser("kabir", "kabir", "Kabir", null, null, 0L)
                    c.db.conversationQueries.upsertConversation(
                        id = HARNESS_CID, type = if (group) "group" else "dm", title = "Trip", avatarUrl = null, lastSeq = 3,
                        lastRev = 3, lastMessageAt = 1_000, preview = null, senderId = "kabir", memberCount = 4, minReadSeq = 0,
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

    private fun ComposeUiTest.names(name: String) = onAllNodesWithText(name, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.show(vm: ThreadViewModel, group: Boolean) {
        setContent { harness.Frame { ThreadScreen(vm, onBack = {}) } }
        waitUntil("the thread", 5_000) { vm.state.value.bubbles.size == 3 && vm.state.value.isGroup == group }
        waitForIdle()
    }

    @Test
    fun `in a group thread each reply names its sender`() = runComposeUiTest {
        val (vm, _) = thread(group = true)
        show(vm, group = true)

        assertEquals(1, names("Priya"), "Priya's reply is named")
        assertEquals(1, names("Kabir"), "Kabir's reply is named")
    }

    @Test
    fun `a DM thread names nobody`() = runComposeUiTest {
        val (vm, _) = thread(group = false)
        show(vm, group = false)

        assertEquals(0, names("Priya"))
        assertEquals(0, names("Kabir"))
    }
}
