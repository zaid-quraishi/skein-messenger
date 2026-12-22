package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ThreadScrollOnSendComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `a reply sent under twenty others comes into view`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "the plan")) + (2L..21L).map { wire(it, parent = "srv-1") }) }
        val root = runBlocking {
            c.write.write {
                c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 30).executeAsList().first { it.body == "the plan" }.local_id
            }
        }
        val vm = screens.open(ThreadViewModel(c, HARNESS_CID, root))
        setContent { harness.Frame { Box(Modifier.size(360.dp, 640.dp)) { ThreadScreen(vm, onBack = {}) } } }
        waitUntil("the thread", 5_000) { vm.state.value.bubbles.size == 21 }
        waitForIdle()
        assertEquals(
            0,
            onAllNodesWithText("line 21", useUnmergedTree = true).fetchSemanticsNodes().size,
            "it opens at the root, the last reply below the fold",
        )

        var sent = false
        runOnUiThread { vm.send(REPLY) { sent = true } }
        waitUntil("the reply is written", 5_000) { sent && vm.state.value.bubbles.any { it.body == REPLY } }
        waitUntil("the reply is in view", 5_000) { onAllNodesWithText(REPLY, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
    }

    private companion object {
        const val REPLY = "MY FRESH REPLY"
    }
}
