package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class VoiceWindowFocusComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private lateinit var window: FocusWindow

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    /** The platform's window, with a focus the test takes away as the shade does. */
    private class FocusWindow(private val real: WindowInfo) : WindowInfo {
        var focused by mutableStateOf(true)
        override val isWindowFocused: Boolean get() = focused
        override val containerSize: IntSize get() = real.containerSize
    }

    private val AppContainer.test: TestPlatform get() = platform as TestPlatform

    private fun AppContainer.voiceMessages(): Int = runBlocking {
        write.write { db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 50).executeAsList().count { it.type == "voice" } }
    }

    private fun ComposeUiTest.open(): Pair<ConversationViewModel, AppContainer> {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello", sender = "peer"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent {
            val real = LocalWindowInfo.current
            val w = remember { FocusWindow(real) }
            window = w
            CompositionLocalProvider(LocalWindowInfo provides w) { harness.Screen(vm) }
        }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        return vm to c
    }

    private fun ComposeUiTest.mic() = onNodeWithContentDescription("Record voice message. Hold to record")

    private fun ComposeUiTest.holdMic(vm: ConversationViewModel) {
        mic().performTouchInput { down(center) }
        waitUntil("the recorder started", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the recording bar shows", 5_000) { onAllNodesWithTag(VoiceTags.BAR).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `the shade pulled over a held note keeps a draft, and the lift sends nothing`() = runComposeUiTest {
        val (vm, c) = open()
        holdMic(vm)
        c.test.monotonicClock.advanceBy(1_800)

        window.focused = false
        waitUntil("a draft waits", 5_000) { vm.media.value is MediaCompose.Draft }
        c.test.monotonicClock.advanceBy(4_000)
        onRoot().performTouchInput { up() }
        waitForIdle()

        assertEquals(0, c.voiceMessages(), "the lift under the shade sends nothing")
        assertTrue(vm.media.value is MediaCompose.Draft, "the draft is kept: ${vm.media.value}")
        assertTrue(File(requireNotNull(c.test.media.testRecorder.path)).exists(), "the recording is kept")
    }

    @Test
    fun `the shade pulled while the recorder starts records nothing`() = runComposeUiTest {
        val (vm, c) = open()
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        mic().performTouchInput { down(center) }
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }

        window.focused = false
        waitForIdle()
        gate.complete(Unit)

        waitUntil("the late recording started", 5_000) { c.test.media.testRecorder.path != null }
        val path = requireNotNull(c.test.media.testRecorder.path)
        waitUntil("and was cancelled at once", 5_000) { vm.media.value == MediaCompose.Idle && !File(path).exists() }
        onRoot().performTouchInput { up() }
        waitForIdle()
        assertEquals(0, c.voiceMessages(), "nothing is sent")
    }

    @Test
    fun `a screen reader's start survives the permission prompt taking the window's focus`() = runComposeUiTest {
        val (vm, c) = open()
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        mic().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }

        window.focused = false
        waitForIdle()
        window.focused = true
        waitForIdle()
        gate.complete(Unit)

        waitUntil("the recorder started", 5_000) { c.test.media.testRecorder.path != null }
        waitUntil("recording, locked", 5_000) {
            vm.composerMedia.voice.value.phase == VoicePhase.Locked && vm.media.value is MediaCompose.Recording
        }
    }

    @Test
    fun `a locked recording goes on under the shade`() = runComposeUiTest {
        val (vm, _) = open()
        holdMic(vm)
        mic().performTouchInput { moveBy(Offset(0f, -(VOICE_LOCK_DP + 8).dp.toPx())) }
        waitUntil("locked", 5_000) { vm.composerMedia.voice.value.phase == VoicePhase.Locked }
        onRoot().performTouchInput { up() }

        window.focused = false
        waitForIdle()

        assertEquals(VoicePhase.Locked, vm.composerMedia.voice.value.phase, "hands-free, it goes on")
        assertTrue(vm.media.value is MediaCompose.Recording, "still recording: ${vm.media.value}")
    }
}
