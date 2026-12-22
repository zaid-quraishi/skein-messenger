package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ReplyIsQuoteTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `a swipe-reply sends a quote and grows no count under the parent`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "Who's in for kayaking?"))) }
        c.db.userQueries.upsertUser("peer", "priya", "Priya", null, null, 0L)
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Who's in for kayaking?")).fetchSemanticsNodes().isNotEmpty() }

        val px = 80f * density.density
        bubbleWith("Who's in for kayaking?").performTouchInput { swipe(center, center + Offset(px, 0f), 300) }
        waitUntil("the reply target is set", 5_000) { vm.replyTo.value?.messageId == "srv-1" }
        runOnUiThread { vm.send("Me!") {} }

        waitUntil("sent, with the parent as its quote", 5_000) {
            vm.replyTo.value == null && vm.state.value.bubbles.any { it.body == "Me!" && it.quote?.messageId == "srv-1" }
        }
        waitUntil("the parent counts it", 5_000) { vm.state.value.bubbles.single { it.localId == "srv-1" }.replyCount == 1L }
        waitUntil("the reply's quote names the parent's author", 5_000) {
            onAllNodes(hasText("Priya") and hasAnyAncestor(hasTestTag(BubbleTags.QUOTE)), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .size == 1
        }
        assertEquals(0, onAllNodes(hasText("repl", substring = true)).fetchSemanticsNodes().size, "no count under the parent")
    }
}
