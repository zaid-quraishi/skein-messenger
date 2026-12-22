package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputSession
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.PlatformTextInputMethodTestOverride
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.input.CommitTextCommand
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class VoiceGestureComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun open(): Pair<ConversationViewModel, AppContainer> {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello", sender = "peer"))) }
        return screens.open(ConversationViewModel(c, HARNESS_CID)) to c
    }

    private val AppContainer.test: TestPlatform get() = platform as TestPlatform

    private fun AppContainer.voiceMessages(): Int = runBlocking {
        write.write { db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 50).executeAsList().count { it.type == "voice" } }
    }

    private fun ComposeUiTest.mic() = onNodeWithContentDescription("Record voice message. Hold to record")

    private fun ComposeUiTest.barShown() = onAllNodesWithTag(VoiceTags.BAR).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.ready(vm: ConversationViewModel) {
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
    }

    @Test
    fun `hold for 1_2 seconds, then release, sends one voice message`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)

        mic().performTouchInput { down(center) }
        waitUntil("the recorder started", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the recording bar shows", 5_000) { barShown() }
        c.test.monotonicClock.advanceBy(1_200)
        mic().performTouchInput { up() }

        waitUntil("one voice message is sent", 5_000) { c.voiceMessages() == 1 }
        waitUntil("the composer is free again", 5_000) { vm.media.value == MediaCompose.Idle }
    }

    @Test
    fun `hold, then slide 130dp left, sends nothing and deletes the file`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)

        mic().performTouchInput { down(center) }
        waitUntil("the recorder started", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the recording bar shows", 5_000) { barShown() }
        c.test.monotonicClock.advanceBy(3_000)
        mic().performTouchInput { moveBy(Offset(-130.dp.toPx(), 0f)) }
        waitUntil("the slide cancelled", 5_000) { vm.media.value == MediaCompose.Idle }
        mic().performTouchInput { up() }

        val path = requireNotNull(c.test.media.testRecorder.path)
        waitUntil("the file is deleted", 5_000) { !File(path).exists() }
        waitForIdle()
        assertFalse(c.voiceMessages() > 0, "nothing is sent")
    }

    @Test
    fun `a tap shows how to record`() = runComposeUiTest {
        val (vm, _) = open()
        ready(vm)

        mic().performTouchInput {
            down(center)
            up()
        }

        waitUntil("the hint shows", 5_000) {
            onAllNodesWithText("Hold to record, release to send").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `a recorder that starts after the release records nothing`() = runComposeUiTest {
        val (vm, c) = open()
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        ready(vm)

        mic().performTouchInput { down(center) }
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        mic().performTouchInput { up() }
        waitForIdle()
        gate.complete(Unit)

        waitUntil("the late recording started", 5_000) { c.test.media.testRecorder.path != null }
        val path = requireNotNull(c.test.media.testRecorder.path)
        waitUntil("and was cancelled at once", 5_000) { vm.media.value == MediaCompose.Idle && !File(path).exists() }
        waitForIdle()
        assertFalse(c.voiceMessages() > 0, "nothing is sent")
    }

    /** Ends the touch the way a window loss does: the platform cancels the pointer. */
    @OptIn(InternalTestApi::class, InternalComposeUiApi::class)
    private fun ComposeUiTest.cancelPointer() = runOnIdle { (this@cancelPointer as SkikoComposeUiTest).scene.cancelPointerInput() }

    private fun ComposeUiTest.holdMic(vm: ConversationViewModel) {
        mic().performTouchInput { down(center) }
        waitUntil("the recorder started", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the recording bar shows", 5_000) { barShown() }
    }

    @Test
    fun `a held recording the window cancels is kept as a draft and not sent`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        holdMic(vm)
        c.test.monotonicClock.advanceBy(1_200)
        cancelPointer()
        c.onBackgrounded()
        waitUntil("a draft waits", 5_000) { vm.media.value is MediaCompose.Draft }
        waitForIdle()
        kotlin.test.assertEquals(0, c.voiceMessages(), "nothing is sent")
    }

    @Test
    fun `a short held recording the window cancels is kept as a draft too`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        holdMic(vm)
        c.test.monotonicClock.advanceBy(400)
        cancelPointer()
        waitUntil("a draft waits", 5_000) { vm.media.value is MediaCompose.Draft }
        val path = requireNotNull(c.test.media.testRecorder.path)
        kotlin.test.assertTrue(File(path).exists(), "the recording is kept")
        kotlin.test.assertTrue(onAllNodesWithText("Hold to record, release to send").fetchSemanticsNodes().isEmpty(), "no hint")
    }

    @Test
    fun `a keyboard closing under the held mic still releases to send`() = runComposeUiTest {
        val (vm, c) = open()
        var keyboard by mutableStateOf(true)
        setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) { harness.Screen(vm) }
                Spacer(Modifier.height(if (keyboard) 300.dp else 0.dp))
            }
        }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        val restingTop = mic().fetchSemanticsNode().boundsInRoot.top
        holdMic(vm)
        keyboard = false
        waitUntil("the composer dropped", 5_000) { mic().fetchSemanticsNode().boundsInRoot.top > restingTop + 100f }
        onRoot().performTouchInput { moveBy(Offset(0f, 1f)) }
        c.test.monotonicClock.advanceBy(1_200)
        onRoot().performTouchInput { up() }
        waitUntil("one voice message is sent", 5_000) { c.voiceMessages() == 1 }
        waitUntil("the composer is free again", 5_000) { vm.media.value == MediaCompose.Idle }
        kotlin.test.assertFalse(HapticFeedbackType.GestureThresholdActivate in harness.haptics.events, "it never locked")
    }

    @Test
    fun `a refused start leaves the mic ready for the next press`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        mic().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        gate.completeExceptionally(SecurityException("RECORD_AUDIO was not granted"))
        waitUntil("the start failed", 5_000) { vm.media.value == MediaCompose.Idle }
        c.test.media.testRecorder.gate = null
        waitForIdle()
        mic().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("the second press records", 5_000) { vm.media.value is MediaCompose.Recording }
    }

    @Test
    fun `while a voice draft waits the round button sends it, not the mic`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        vm.startRecording()
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        vm.stopRecording()
        waitUntil("a voice draft waits", 5_000) { (vm.media.value as? MediaCompose.Draft)?.staged?.kind == AttachmentKind.VOICE }
        waitForIdle()
        kotlin.test.assertTrue(
            onAllNodesWithContentDescription("Record voice message. Hold to record").fetchSemanticsNodes().isEmpty(),
            "no mic",
        )
        // The draft's own Send, not the locked recording's: the stop ended the gesture too.
        kotlin.test.assertEquals(VoicePhase.Idle, vm.composerMedia.voice.value.phase, "no recording gesture is left")
        onNodeWithContentDescription("Send voice message").performClick()
        waitUntil("the draft is sent", 5_000) { c.voiceMessages() == 1 }
        waitUntil("the mic is back", 5_000) {
            onAllNodesWithContentDescription("Record voice message. Hold to record").fetchSemanticsNodes().isNotEmpty()
        }
        mic().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("a new recording starts", 5_000) { vm.media.value is MediaCompose.Recording }
    }

    @Test
    fun `sliding keeps Slide to cancel clear of the grown mic`() = runComposeUiTest {
        val (vm, _) = open()
        ready(vm)
        holdMic(vm)
        mic().performTouchInput { moveBy(Offset(-36.dp.toPx(), 0f)) }
        waitForIdle()
        val micRest = mic().getBoundsInRoot()
        val label = onNodeWithText("Slide to cancel").getBoundsInRoot()
        val micVisibleLeft = (micRest.left + micRest.right) / 2 - 36.dp - (48.dp * HELD_SCALE) / 2
        kotlin.test.assertTrue(label.right <= micVisibleLeft, "the label ends at ${label.right}, the mic starts at $micVisibleLeft")
        mic().performTouchInput { up() }
    }

    @Test
    fun `a second tap while the first start is pending records nothing`() = runComposeUiTest {
        val (vm, c) = open()
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        ready(vm)
        mic().performTouchInput {
            down(center)
            up()
        }
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        mic().performTouchInput {
            down(center)
            up()
        }
        waitForIdle()
        gate.complete(Unit)

        waitUntil("the late recording started", 5_000) { c.test.media.testRecorder.path != null }
        val path = requireNotNull(c.test.media.testRecorder.path)
        waitUntil("and was cancelled at once", 5_000) { vm.media.value == MediaCompose.Idle && !File(path).exists() }
        kotlin.test.assertEquals(VoicePhase.Idle, vm.composerMedia.voice.value.phase)
        kotlin.test.assertFalse(c.test.media.testRecorder.active, "the recorder is free")
    }

    @Test
    fun `a hold that follows a tap while the start is pending is a hold`() = runComposeUiTest {
        val (vm, c) = open()
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        ready(vm)
        mic().performTouchInput {
            down(center)
            up()
        }
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        mic().performTouchInput { down(center) }
        waitForIdle()
        gate.complete(Unit)

        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("held, not locked", 5_000) { vm.composerMedia.voice.value.phase == VoicePhase.Held }
        c.test.monotonicClock.advanceBy(1_500)
        mic().performTouchInput { up() }
        waitUntil("one voice message is sent", 5_000) { c.voiceMessages() == 1 }
    }

    @Test
    fun `a voice draft owns the input row, and discarding it gives the field back`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        vm.startRecording()
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        vm.composerMedia.onInterrupted()
        waitUntil("a voice draft waits", 5_000) { (vm.media.value as? MediaCompose.Draft)?.staged?.kind == AttachmentKind.VOICE }
        waitForIdle()
        kotlin.test.assertTrue(onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty(), "the field cannot be reached")
        kotlin.test.assertTrue(
            onAllNodes(hasContentDescription("Discard attachment") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)))
                .fetchSemanticsNodes().isNotEmpty(),
            "the draft's bar is in the pill",
        )
        onNodeWithContentDescription("Send voice message").performClick()
        waitUntil("the draft is sent", 5_000) { c.voiceMessages() == 1 }
        waitUntil("the field is back", 5_000) { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }

        vm.startRecording()
        waitUntil("recording again", 5_000) { vm.media.value is MediaCompose.Recording }
        vm.composerMedia.onInterrupted()
        waitUntil("another draft", 5_000) { vm.media.value is MediaCompose.Draft }
        waitForIdle()
        onNode(hasContentDescription("Discard attachment") and hasAnyAncestor(hasTestTag(ComposerTags.PILL))).performClick()
        waitUntil("the field and the mic are back", 5_000) {
            onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodesWithContentDescription("Record voice message. Hold to record").fetchSemanticsNodes().isNotEmpty()
        }
        kotlin.test.assertEquals(1, c.voiceMessages(), "nothing more was sent")
    }

    @Test
    fun `a held or locked recording keeps the reply's quote above the bar`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "Let me know by tonight", sender = "peer"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        ready(vm)
        runOnUiThread { vm.replyTo(vm.state.value.bubbles.single()) }
        waitUntil("the reply block shows", 5_000) { quoteInPill().fetchSemanticsNodes().isNotEmpty() }
        holdMic(vm)
        waitUntil("held", 5_000) { vm.composerMedia.voice.value.phase == VoicePhase.Held }
        assertQuoteAboveBar()

        onRoot().performTouchInput { moveBy(Offset(0f, -(VOICE_LOCK_DP + 8).dp.toPx())) }
        waitUntil("locked", 5_000) { vm.composerMedia.voice.value.phase == VoicePhase.Locked }
        onRoot().performTouchInput { up() }
        waitForIdle()
        assertQuoteAboveBar()
    }

    private fun ComposeUiTest.quoteInPill() =
        onAllNodes(hasText("Let me know by tonight") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)), useUnmergedTree = true)

    /** The quote's text is on screen, and its block sits right on top of the bar. */
    private fun ComposeUiTest.assertQuoteAboveBar() {
        onNode(hasText("Let me know by tonight") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)), useUnmergedTree = true)
            .assertIsDisplayed()
        val q = onNode(hasTestTag(BubbleTags.QUOTE) and hasAnyAncestor(hasTestTag(ComposerTags.PILL)), useUnmergedTree = true)
            .getBoundsInRoot()
        val bar = onNodeWithTag(VoiceTags.BAR, useUnmergedTree = true).getBoundsInRoot()
        kotlin.test.assertTrue(q.bottom <= bar.top + 1.dp && bar.top - q.bottom < 8.dp, "quote $q, bar $bar")
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `keys under a locked recording reach nothing, and the note is what sends`() = runComposeUiTest {
        val (vm, c) = open()
        var request: PlatformTextInputMethodRequest? = null
        val ime = object : PlatformTextInputSession {
            override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
                this@VoiceGestureComposeTest.captured = request
                awaitCancellation()
            }
        }
        setContent { PlatformTextInputMethodTestOverride(ime) { harness.Screen(vm) } }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        onNode(hasSetTextAction()).performClick()
        waitUntil("the keyboard is connected", 5_000) { captured != null }
        request = captured

        holdMic(vm)
        onRoot().performTouchInput { moveBy(Offset(0f, -(VOICE_LOCK_DP + 8).dp.toPx())) }
        waitUntil("locked", 5_000) { vm.composerMedia.voice.value.phase == VoicePhase.Locked }
        onRoot().performTouchInput { up() }
        waitForIdle()
        runOnUiThread { requireNotNull(request).onEditCommand(listOf(CommitTextCommand("as", 1))) }
        waitForIdle()
        kotlin.test.assertEquals("", vm.composer.text.toString(), "nothing reached the hidden field")

        onNodeWithContentDescription("Stop and review").performClick()
        waitUntil("the note waits", 5_000) { (vm.media.value as? MediaCompose.Draft)?.staged?.kind == AttachmentKind.VOICE }
        waitForIdle()
        onNodeWithContentDescription("Send voice message").performClick()
        waitUntil("the note is sent", 5_000) { c.voiceMessages() == 1 }
        kotlin.test.assertEquals(1, c.messageCount(), "my one message is the note: no stray text was sent")
    }

    /**
     * The keyboard session the last focused field opened, for
     * [PlatformTextInputMethodTestOverride].
     */
    private var captured: PlatformTextInputMethodRequest? = null

    private fun AppContainer.messageCount(): Int = runBlocking {
        write.write { db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 50).executeAsList().count { it.sender_id == HARNESS_ME } }
    }

    @Test
    fun `a press the microphone permission refuses says so`() = runComposeUiTest {
        val (vm, c) = open()
        ready(vm)
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        mic().performTouchInput { down(center) }
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        gate.completeExceptionally(chat.skein.platform.MicrophoneRefused())
        mic().performTouchInput { up() }
        waitUntil("the start ended", 5_000) { vm.media.value == MediaCompose.Idle }
        waitUntil("the notice shows", 5_000) {
            onAllNodesWithText("Microphone access is off", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        kotlin.test.assertEquals(InsertNoticeReason.MicOff, vm.composerMedia.notice.value)
        onNodeWithText("Settings").assertIsDisplayed()

        vm.composerMedia.dismissMediaNotice()
        val again = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = again
        waitForIdle()
        mic().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil("starting again", 5_000) { vm.media.value == MediaCompose.Staging }
        again.completeExceptionally(chat.skein.platform.MicrophoneRefused())
        waitUntil("the screen reader's start says so too", 5_000) { vm.composerMedia.notice.value == InsertNoticeReason.MicOff }
    }

    @Test
    fun `a reply while a voice note owns the row raises no keyboard`() = runComposeUiTest {
        val (vm, _) = open()
        ready(vm)
        vm.startRecording()
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        vm.composerMedia.onInterrupted()
        waitUntil("a voice draft waits", 5_000) { (vm.media.value as? MediaCompose.Draft)?.staged?.kind == AttachmentKind.VOICE }
        waitForIdle()
        val shows = harness.keyboard.shows

        runOnUiThread { vm.replyTo(vm.state.value.bubbles.single()) }
        waitUntil("the quote is in the pill", 5_000) {
            onAllNodes(
                hasText("hello") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        kotlin.test.assertEquals(shows, harness.keyboard.shows, "no keyboard over the note")
        kotlin.test.assertTrue(onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty(), "the field stays out of reach")
        kotlin.test.assertTrue(
            onAllNodes(
                hasContentDescription("Discard attachment") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
            ).fetchSemanticsNodes().isNotEmpty(),
            "the note keeps the row",
        )
    }

    /** The control: with no note, a reply raises the keyboard. */
    @Test
    fun `a reply with no voice note raises the keyboard`() = runComposeUiTest {
        val (vm, _) = open()
        ready(vm)
        val shows = harness.keyboard.shows
        runOnUiThread { vm.replyTo(vm.state.value.bubbles.single()) }
        waitUntil("the keyboard rises", 5_000) { harness.keyboard.shows > shows }
    }

    private companion object {
        const val HELD_SCALE = 1.6f
    }
}
