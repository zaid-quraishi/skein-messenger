package chat.skein.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HeaderHeightParityComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.headerHeight() = onNodeWithTag(HeaderTags.HEADER).getBoundsInRoot().let { it.bottom - it.top }

    @Test
    fun `the conversation's header keeps its height in selection`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "hello"))) }, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        waitForIdle()
        val header = headerHeight()

        runOnIdle { vm.toggleSelect(vm.state.value.bubbles.single().localId) }
        waitUntil("selection mode", 5_000) { vm.selection.value.isNotEmpty() }
        waitForIdle()

        assertEquals(header, headerHeight(), "the selection bar is the header's height")
    }

    @Test
    fun `a thread's header keeps its height in selection`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "the plan"), wire(2, body = "count me in", parent = "srv-1"))) }
        val root = runBlocking {
            c.write.write {
                c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 10).executeAsList().first { it.body == "the plan" }.local_id
            }
        }
        val vm = screens.open(ThreadViewModel(c, HARNESS_CID, root))
        setContent { harness.Frame { ThreadScreen(vm, onBack = {}) } }
        waitUntil("the thread", 5_000) { vm.state.value.bubbles.size == 2 }
        waitForIdle()
        val header = headerHeight()

        runOnIdle { vm.toggleSelect(vm.state.value.bubbles.last().localId) }
        waitUntil("selection mode", 5_000) { vm.selection.value.isNotEmpty() }
        waitForIdle()

        assertEquals(header, headerHeight(), "the selection bar is the header's height")
    }
}
