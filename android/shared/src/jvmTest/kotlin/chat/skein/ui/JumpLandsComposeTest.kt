package chat.skein.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class JumpLandsComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.open(reply: Boolean = false): ConversationViewModel {
        val messages = (1..TOTAL).map { seq ->
            if (reply && seq == TOTAL) wire(seq, body = "a reply", parent = "srv-$TARGET") else wire(seq)
        }
        val c = runBlocking { harness.container(messages) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID, markerSource = { null }))
        setContent { harness.Screen(vm) }
        waitUntil("the newest row shows", 10_000) { shown(if (reply) "a reply" else "line $TOTAL") }
        return vm
    }

    /** Whether the bubble reading [text] is on screen: composed, and inside the window. */
    private fun ComposeUiTest.shown(text: String): Boolean {
        val root = onRoot().fetchSemanticsNode().boundsInRoot
        return onAllNodes(hasText(text) and hasTestTag(BubbleTags.BUBBLE)).fetchSemanticsNodes().any { node ->
            val bounds: Rect = node.boundsInRoot
            bounds.height > 0f && bounds.bottom > root.top && bounds.top < root.bottom
        }
    }

    @Test
    fun `a jump 380 rows back shows its target`() = runComposeUiTest {
        val vm = open()
        runOnUiThread { vm.jumpToSeq(TARGET) }
        mainClock.advanceTimeByFrame()
        waitUntil("line $TARGET shows", 6_000) { shown("line $TARGET") }
    }

    @Test
    fun `a tap on a quote whose original is 380 rows back shows the original`() = runComposeUiTest {
        open(reply = true)
        onNode(hasTestTag(BubbleTags.QUOTE), useUnmergedTree = true).performClick()
        waitUntil("line $TARGET shows", 6_000) { shown("line $TARGET") }
    }

    private companion object {
        const val TOTAL = 400L
        const val TARGET = 20L
    }
}
