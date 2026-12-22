package chat.skein.ui

import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The race behind VoiceGestureComposeTest's flake: a recording stopped the moment it is seen to
 * start. `startRecording` published `Recording` and then marked the hands-free gesture Locked,
 * as two writes; a stop landing between them reset the gesture, and the Locked write then came
 * after it. The draft waited under a round button in its locked form, whose press is the
 * recording's Send: with no recording left it did nothing, and the draft was never sent.
 */
class VoiceStartStopRaceTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT_NS
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, what)
            Thread.onSpinWait()
        }
    }

    @Test
    fun `a recording stopped the moment it starts leaves no gesture behind`() {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        val media = vm.composerMedia
        repeat(ROUNDS) { round ->
            assertTrue(vm.startRecording(), "round $round: the composer is free")
            await("round $round: recording") { vm.media.value is MediaCompose.Recording }
            vm.stopRecording()
            await("round $round: a draft") { vm.media.value is MediaCompose.Draft }
            assertEquals(VoicePhase.Idle, media.voice.value.phase, "round $round: the stopped recording's gesture is over")
            media.discardDraft()
            await("round $round: free again") { vm.media.value == MediaCompose.Idle }
        }
    }

    private companion object {
        const val ROUNDS = 500
        const val WAIT_NS = 5_000_000_000L
    }
}
