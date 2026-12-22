package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class KeyboardReturnComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private lateinit var window: FocusWindow

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private class FocusWindow(private val real: WindowInfo) : WindowInfo {
        var focused by mutableStateOf(true)
        override val isWindowFocused: Boolean get() = focused
        override val containerSize: IntSize get() = real.containerSize
    }

    /**
     * The keyboard, as the IME answers it: a request from a window without focus is dropped.
     */
    private inner class ImeKeyboard : SoftwareKeyboardController {
        var shown = 0
        var dropped = 0

        override fun show() {
            if (window.isWindowFocused) shown++ else dropped++
        }

        override fun hide() = Unit
    }

    private val ime = ImeKeyboard()

    private fun ComposeUiTest.open(): ConversationViewModel {
        val c =
            runBlocking { harness.container(listOf(wire(1, body = "hello", sender = "peer"), wire(2, body = "mine", sender = HARNESS_ME))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent {
            val real = LocalWindowInfo.current
            val w = remember { FocusWindow(real) }
            window = w
            CompositionLocalProvider(LocalWindowInfo provides w) {
                harness.Frame {
                    CompositionLocalProvider(LocalSoftwareKeyboardController provides ime) {
                        ConversationScreen(vm = vm, onBack = {}, onViewImage = {}, onOpenThread = {})
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.size == 2 }
        return vm
    }

    private fun ComposeUiTest.fieldFocused() = onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `Edit chosen from a menu raises the keyboard once the menu has given the window back`() = runComposeUiTest {
        val vm = open()
        window.focused = false // the More menu's popup holds the window's focus
        runOnIdle { vm.beginEdit(vm.state.value.bubbles.first { it.mine }) }
        waitForIdle()
        window.focused = true // the menu has closed
        waitForIdle()

        assertEquals(true, fieldFocused(), "the edit field has the caret")
        assertEquals(1, ime.shown, "the keyboard is asked for with the window focused (${ime.dropped} dropped)")
    }

    @Test
    fun `returning to the window does not raise the keyboard, and a tap does`() = runComposeUiTest {
        open()
        onNode(hasSetTextAction()).performClick()
        waitUntil("the field has focus", 5_000) { fieldFocused() }

        // A sheet opens over the chat, or the user goes to another app, and comes back.
        window.focused = false
        waitForIdle()
        val shows = ime.shown + ime.dropped
        window.focused = true
        waitForIdle()

        assertEquals(false, fieldFocused(), "the field let go of focus, so nothing raises the keyboard on return")
        assertEquals(shows, ime.shown + ime.dropped, "the keyboard is not asked for")

        onNode(hasSetTextAction()).performClick()
        waitUntil("a tap focuses the field again", 5_000) { fieldFocused() }
    }
}
