package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ComposerReplyComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(
            runBlocking {
                harness.container(listOf(wire(1, body = "Who's in?")))
            },
            HARNESS_CID,
        ),
    )

    @Test
    fun `the quote sits inside the pill, and close clears it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnUiThread { vm.replyTo(vm.state.value.bubbles.single()) }
        waitUntil("the reply block shows", 5_000) {
            onAllNodes(
                hasTestTag(BubbleTags.QUOTE) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
                useUnmergedTree = true,
            )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val pill = onNodeWithTag(ComposerTags.PILL, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val quote = onNode(
            hasTestTag(BubbleTags.QUOTE) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
            useUnmergedTree = true,
        )
            .getUnclippedBoundsInRoot()
        assertTrue(
            quote.top >= pill.top && quote.bottom <= pill.bottom && quote.left >= pill.left && quote.right <= pill.right,
            "quote $quote in pill $pill",
        )

        onNodeWithContentDescription("Cancel reply").performClick()
        waitUntil("the target is cleared", 5_000) { vm.replyTo.value == null }
    }

    @Test
    fun `send carries the parent and then clears it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnUiThread {
            vm.replyTo(vm.state.value.bubbles.single())
            vm.composer.setTextAndPlaceCursorAtEnd("Me!")
        }
        waitUntil(timeoutMillis = 5_000) {
            onAllNodes(androidx.compose.ui.test.hasContentDescription("Send — hold to schedule")).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithContentDescription("Send — hold to schedule").performClick()
        waitUntil("sent as a reply", 5_000) { vm.state.value.bubbles.any { it.body == "Me!" && it.quote?.messageId == "srv-1" } }
        waitUntil(timeoutMillis = 5_000) { vm.replyTo.value == null }
        assertNull(vm.replyTo.value)
        assertTrue(onAllNodes(hasText("Me!") and hasTestTag(BubbleTags.BUBBLE)).fetchSemanticsNodes().isNotEmpty())
    }
}
