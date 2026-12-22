package chat.skein.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.platform.TestPlatform
import chat.skein.platform.WindowChrome
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class VoiceKeepsScreenOnComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    /** What the screen asked of the window: the last keep-screen-on request, and how many. */
    private class AwakeWindow : WindowChrome {
        var on = false
        var calls = 0

        override fun setDarkSurround(dark: Boolean) = Unit

        override fun keepScreenOn(on: Boolean) {
            this.on = on
            calls++
        }
    }

    @Test
    fun `the screen stays on while a locked recording runs, and lets go at the stop`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }
        val window = AwakeWindow()
        (c.platform as TestPlatform).window = window
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        onNodeWithContentDescription("Record voice message. Hold to record").performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("locked", 5_000) { vm.media.value is MediaCompose.Recording && vm.composerMedia.voice.value.phase == VoicePhase.Locked }
        waitForIdle()
        assertEquals(true, window.on, "kept awake while recording")

        onNodeWithContentDescription("Stop and review").performClick()
        waitUntil("the draft", 5_000) { vm.media.value is MediaCompose.Draft }
        waitForIdle()
        assertEquals(false, window.on, "and let go once it stops")
    }
}
