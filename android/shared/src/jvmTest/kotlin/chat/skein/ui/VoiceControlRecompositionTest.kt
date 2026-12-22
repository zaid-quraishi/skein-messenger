package chat.skein.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class VoiceControlRecompositionTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `thirty held moves recompose no reader of the phase`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        var reads = 0
        lateinit var control: VoiceControl
        setContent {
            control = rememberVoiceControl(vm)
            PhaseProbe(vm) { reads++ }
        }
        waitForIdle()
        runOnIdle { control.on(VoiceEvent.Press) }
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording && vm.composerMedia.voice.value.phase == VoicePhase.Held }
        waitForIdle()
        val before = reads
        repeat(MOVES) { i ->
            runOnIdle { control.on(VoiceEvent.Move(dx = -(i + 1f), dy = -(i % 5f))) }
            waitForIdle()
        }
        assertEquals(before, reads, "moves recomposed the phase reader")
    }

    private companion object {
        const val MOVES = 30
    }
}

@Composable
private fun PhaseProbe(vm: ConversationViewModel, onRecompose: () -> Unit) {
    val gesture by vm.composerMedia.voice.collectAsState()

    @Suppress("UNUSED_VARIABLE")
    val recording = gesture.phase == VoicePhase.Held || gesture.phase == VoicePhase.Locked
    SideEffect { onRecompose() }
}
