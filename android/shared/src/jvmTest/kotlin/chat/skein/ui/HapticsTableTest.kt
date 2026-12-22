package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HapticsTableTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.open(): ConversationViewModel {
        val vm = screens.open(ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "hello"))) }, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        waitForIdle()
        return vm
    }

    private val events get() = harness.haptics.events

    private fun ComposeUiTest.holdMic(vm: ConversationViewModel) {
        onNodeWithContentDescription("Record voice message. Hold to record").performTouchInput { down(center) }
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the bar shows", 5_000) { onAllNodesWithTag(VoiceTags.BAR).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a long-press selecting a message is one LongPress`() = runComposeUiTest {
        open()
        bubbleWith("hello").performTouchInput { longClick() }
        waitForIdle()
        assertEquals(listOf(HapticFeedbackType.LongPress), events)
    }

    @Test
    fun `a swipe past 64dp is one GestureThresholdActivate`() = runComposeUiTest {
        open()
        bubbleWith("hello").performTouchInput { swipe(center, center + Offset(80.dp.toPx(), 0f), 300) }
        waitForIdle()
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), events)
    }

    @Test
    fun `a reaction picked from the bar is one Confirm after the LongPress`() = runComposeUiTest {
        open()
        bubbleWith("hello").performTouchInput { longClick() }
        waitUntil("the bar", 5_000) { onAllNodesWithTag(ReactionTags.BAR, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasText("👍") and hasAnyAncestor(hasTestTag(ReactionTags.BAR))).performClick()
        waitForIdle()
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.Confirm), events)
    }

    @Test
    fun `a double-tap heart is one Confirm`() = runComposeUiTest {
        open()
        bubbleWith("hello").performTouchInput { doubleClick() }
        waitForIdle()
        assertEquals(listOf(HapticFeedbackType.Confirm), events)
    }

    @Test
    fun `a recording starting is one LongPress`() = runComposeUiTest {
        val vm = open()
        holdMic(vm)
        assertEquals(listOf(HapticFeedbackType.LongPress), events)
        onNodeWithContentDescription("Record voice message. Hold to record").performTouchInput { up() }
    }

    @Test
    fun `a recording locking is one GestureThresholdActivate`() = runComposeUiTest {
        val vm = open()
        holdMic(vm)
        onNodeWithContentDescription("Record voice message. Hold to record").performTouchInput { moveBy(Offset(0f, -80.dp.toPx())) }
        waitForIdle()
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.GestureThresholdActivate), events)
    }

    @Test
    fun `a recording slid away is one Reject`() = runComposeUiTest {
        val vm = open()
        holdMic(vm)
        onNodeWithContentDescription("Record voice message. Hold to record").performTouchInput { moveBy(Offset(-130.dp.toPx(), 0f)) }
        waitUntil("cancelled", 5_000) { vm.media.value == MediaCompose.Idle }
        assertEquals(listOf(HapticFeedbackType.LongPress, HapticFeedbackType.Reject), events)
        onNodeWithContentDescription("Record voice message. Hold to record").performTouchInput { up() }
    }
}
