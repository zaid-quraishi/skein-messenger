package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ComposerButtonPressTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `a held Send leaves the page outside its circle untouched`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "hello"))) }, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnIdle { vm.composer.setTextAndPlaceCursorAtEnd("hi") }
        waitUntil("Send shows", 5_000) { onAllNodesWithContentDescription(SEND).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()

        val frame = onNodeWithContentDescription(SEND).getUnclippedBoundsInRoot()
        val d = density.density
        val x = (frame.left.value * d).toInt() + 2
        val y = (frame.top.value * d).toInt() + 2
        val before = onRoot().captureToImage().pixel(x, y)

        mainClock.autoAdvance = false
        onNodeWithContentDescription(SEND).performTouchInput { down(center) }
        mainClock.advanceTimeBy(PRESS_MS)
        val held = onRoot().captureToImage().pixel(x, y)
        onNodeWithContentDescription(SEND).performTouchInput { cancel() }
        mainClock.autoAdvance = true

        assertTrue(held.near(before), "outside the circle, held: $held, at rest: $before")
    }

    private companion object {
        const val SEND = "Send — hold to schedule"
        const val PRESS_MS = 300L
    }
}
