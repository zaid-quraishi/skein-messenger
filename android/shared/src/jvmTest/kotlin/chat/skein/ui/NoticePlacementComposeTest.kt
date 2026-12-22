package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NoticePlacementComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.mic() = onNodeWithContentDescription("Record voice message. Hold to record")

    @Test
    fun `the voice hint sits above the composer and the mic can be held under it`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        mic().performTouchInput {
            down(center)
            up()
        }
        waitUntil("the hint shows", 5_000) { onAllNodesWithText(HINT).fetchSemanticsNodes().isNotEmpty() }

        val hint = onNodeWithText(HINT).getBoundsInRoot()
        val mic = mic().getBoundsInRoot()
        val field = onNode(hasSetTextAction()).getBoundsInRoot()
        assertTrue(hint.bottom <= mic.top, "the hint (${hint.bottom}) ends above the mic (${mic.top})")
        assertTrue(hint.bottom <= field.top, "and above the field (${field.top})")

        mic().performTouchInput { down(center) }
        waitUntil("holding the mic records while the hint shows", 5_000) { vm.media.value is MediaCompose.Recording }
        mic().performTouchInput { up() }
    }

    @Test
    fun `the latest button rises above a notice and stays tappable`() = runComposeUiTest {
        val c = runBlocking { harness.container((1L..60L).map { wire(it) }) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.size >= 40 }
        waitForIdle()
        onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        waitUntil("the latest button shows", 5_000) { onAllNodesWithTag(TranscriptTags.LATEST_BUTTON).fetchSemanticsNodes().isNotEmpty() }

        mic().performTouchInput {
            down(center)
            up()
        }
        waitUntil("the hint shows", 5_000) { onAllNodesWithText(HINT).fetchSemanticsNodes().isNotEmpty() }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()

        val button = onNodeWithTag(TranscriptTags.LATEST_BUTTON).getBoundsInRoot()
        val notice = onNodeWithTag(TranscriptTags.NOTICE).getBoundsInRoot()
        assertTrue(
            button.bottom <= notice.top,
            "the button (${button.top}..${button.bottom}) clears the notice (${notice.top}..${notice.bottom})",
        )

        onNodeWithTag(TranscriptTags.LATEST_BUTTON).performClick()
        waitUntil("the tap took the list to the newest", 5_000) {
            onAllNodesWithTag(TranscriptTags.LATEST_BUTTON).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun `a new notice replaces the one showing`() = runComposeUiTest {
        var notice: (String) -> Unit = {}
        setContent {
            val snackbar = remember { SnackbarHostState() }
            notice = rememberNotice(snackbar)
            Box { SnackbarHost(snackbar) }
        }
        mainClock.autoAdvance = false
        runOnIdle { notice("A") }
        mainClock.advanceTimeBy(100)
        runOnIdle { notice("B") }
        mainClock.advanceTimeBy(500)
        waitForIdle()

        assertTrue(onAllNodesWithText("A").fetchSemanticsNodes().isEmpty(), "A is gone")
        assertTrue(onAllNodesWithText("B").fetchSemanticsNodes().isNotEmpty(), "B shows at once")
    }

    private companion object {
        const val HINT = "Hold to record, release to send"
    }
}
