package chat.skein.ui

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReactionBarComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "first"), wire(2, body = "second"))) }, HARNESS_CID),
    )

    @Test
    fun `one selected shows the bar and two hide it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }

        bubbleWith("second").performClick()
        waitUntil("two selected: no bar", 5_000) { vm.selection.value.size == 2 && !barShown() }
    }

    @Test
    fun `a pick reacts and ends selection, and picking mine again clears it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }
        onNode(hasText("👍") and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).performClick()
        waitUntil("👍 is mine and selection ended", 5_000) { mine(vm) == "👍" && vm.selection.value.isEmpty() }
        assertTrue(HapticFeedbackType.Confirm in harness.haptics.events, "a Confirm haptic")

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }
        onNode(hasText("👍") and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).performClick()
        waitUntil("mine is cleared", 5_000) { mine(vm) == null && vm.selection.value.isEmpty() }
    }

    @Test
    fun `my reaction's cell is selected, and the others are not`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }
        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }
        onNode(hasText("👍") and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).performClick()
        waitUntil("👍 is mine", 5_000) { mine(vm) == "👍" && vm.selection.value.isEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }
        onNode(hasText("👍") and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).assertIsSelected()
        listOf("❤️", "😂", "😮", "😢", "🙏").forEach { other ->
            onNode(hasText(other) and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).assertIsNotSelected()
        }
    }

    @Test
    fun `plus opens the picker and its emoji reacts`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows", 5_000) { barShown() }
        onNodeWithContentDescription("More reactions").performClick()
        waitUntil("the picker shows", 5_000) { onAllNodes(hasText("🎉")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("🎉").performClick()
        waitUntil("🎉 is mine", 5_000) { mine(vm) == "🎉" && vm.selection.value.isEmpty() }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.barShown() =
        onAllNodes(hasContentDescription("More reactions")).fetchSemanticsNodes().isNotEmpty()

    private fun mine(vm: ConversationViewModel) =
        vm.state.value.bubbles.single { it.localId == "srv-1" }.reactions.singleOrNull { it.mine }?.emoji
}
