package chat.skein.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A locked recording's life around the screen: leaving the chat ends it and frees the
 * recorder, Back ends it before it can leave the chat, a rebuilt screen finds it again, and a
 * recorder that starts after the app went to the background records nothing.
 */
@OptIn(ExperimentalTestApi::class)
class VoiceLifecycleComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private val AppContainer.test: TestPlatform get() = platform as TestPlatform

    private fun container(): AppContainer = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }

    private fun ComposeUiTest.mic() = onNodeWithContentDescription("Record voice message. Hold to record")

    private fun ComposeUiTest.barShown() = onAllNodesWithTag(VoiceTags.BAR).fetchSemanticsNodes().isNotEmpty()

    /** Hold, slide up past the lock, and let go: a hands-free recording. */
    private fun ComposeUiTest.lock(vm: ConversationViewModel, c: AppContainer) {
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        mic().performTouchInput { down(center) }
        waitUntil("the recorder started", 5_000) { vm.media.value is MediaCompose.Recording }
        waitUntil("the recording bar shows", 5_000) { barShown() }
        c.test.monotonicClock.advanceBy(2_000)
        onRoot().performTouchInput { moveBy(Offset(0f, -90.dp.toPx())) }
        onRoot().performTouchInput { up() }
        waitUntil("locked", 5_000) { onAllNodesWithContentDescription("Delete recording").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `leaving the chat during a locked recording frees the recorder`() = runComposeUiTest {
        val c = container()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        var left = false
        setContent { harness.Screen(vm, onBack = { left = true }) }
        lock(vm, c)
        val path = requireNotNull(c.test.media.testRecorder.path)
        // The chat leaves: its ViewModel is cleared, as the back stack does.
        screens.closeAll()
        waitUntil("the recording was cancelled", 5_000) { !File(path).exists() && !c.test.media.testRecorder.active }
        val next = screens.open(ConversationViewModel(c, HARNESS_CID))
        next.startRecording()
        waitUntil("the next chat can record", 5_000) { next.media.value is MediaCompose.Recording }
        assertFalse(left)
    }

    @Test
    fun `Back during a locked recording ends it and stays in the chat`() = runComposeUiTest {
        val c = container()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        var left = false
        setContent { harness.Screen(vm, onBack = { left = true }) }
        lock(vm, c)
        harness.back.pressBack()
        waitUntil("the recording ended", 5_000) { vm.media.value !is MediaCompose.Recording }
        assertFalse(left, "Back was the recording's, not the chat's")
        waitForIdle()
        assertFalse(barShown())
    }

    @Test
    fun `a rebuilt screen finds a locked recording again`() = runComposeUiTest {
        val c = container()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        var shown by mutableStateOf(true)
        setContent { if (shown) harness.Screen(vm) }
        lock(vm, c)
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()
        assertTrue(vm.media.value is MediaCompose.Recording, "the recorder is still running")
        waitUntil("the bar is back", 5_000) { barShown() }
        assertTrue(onAllNodesWithContentDescription("Delete recording").fetchSemanticsNodes().isNotEmpty(), "with its bin")
        assertTrue(onAllNodesWithContentDescription("Stop and review").fetchSemanticsNodes().isNotEmpty(), "and its stop")
    }

    private suspend fun AppContainer.conversation(type: String, membersCanSend: Long) = write.write {
        db.conversationQueries.upsertConversation(
            id = HARNESS_CID, type = type, title = if (type == "group") "Notices" else null, avatarUrl = null, lastSeq = 1, lastRev = 1,
            lastMessageAt = 1_000, preview = null, senderId = "peer", memberCount = 2, minReadSeq = 0,
            minDeliveredSeq = 0, folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = membersCanSend, membersCanEditInfo = 0, request = 0, pending = 0,
        )
        db.participantQueries.upsertRosterMember(HARNESS_CID, HARNESS_ME, "member", 1)
        db.participantQueries.upsertRosterMember(HARNESS_CID, "peer", "admin", 1)
    }

    @Test
    fun `a locked recording ends when the group turns admins-only`() = runComposeUiTest {
        val c = container()
        runBlocking { c.conversation("group", membersCanSend = 1) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        lock(vm, c)
        val path = requireNotNull(c.test.media.testRecorder.path)

        runBlocking { c.conversation("group", membersCanSend = 0) }
        waitUntil("the composer is gone", 5_000) {
            onAllNodesWithText("Only admins can send messages").fetchSemanticsNodes().isNotEmpty()
        }
        waitUntil("the recording ended", 5_000) {
            vm.media.value !is MediaCompose.Recording && !c.test.media.testRecorder.active && !File(path).exists()
        }
    }

    @Test
    fun `a locked recording ends when the peer is blocked`() = runComposeUiTest {
        val c = container()
        runBlocking { c.conversation("dm", membersCanSend = 1) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        lock(vm, c)
        val path = requireNotNull(c.test.media.testRecorder.path)

        // The block as the device mirrors it once the server has taken it
        // (BlockRepository.block).
        runBlocking { c.write.write { c.db.blockQueries.upsertBlock("peer", 0) } }
        waitUntil("the recording ended", 5_000) {
            vm.media.value !is MediaCompose.Recording && !c.test.media.testRecorder.active && !File(path).exists()
        }
    }

    @Test
    fun `leaving the chat while the recorder starts leaves no recorder running`() = runComposeUiTest {
        val c = container()
        val recorder = c.test.media.testRecorder
        val latch = java.util.concurrent.CountDownLatch(1)
        recorder.ioLatch = latch
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        vm.startRecording()
        waitUntil("the start is in its blocking work", 5_000) { recorder.inIo }
        // The blocking work finishes 300 ms after the chat leaves (closing waits for the
        // screen's work, so the release is started first).
        Thread {
            Thread.sleep(300)
            latch.countDown()
        }.start()
        screens.closeAll()
        waitUntil("the late recorder started", 5_000) { recorder.path != null }
        val path = requireNotNull(recorder.path)
        waitUntil("and was released with its file", 5_000) { !recorder.active && !File(path).exists() }
        recorder.ioLatch = null
        val next = screens.open(ConversationViewModel(c, HARNESS_CID))
        next.startRecording()
        waitUntil("the next chat can record", 5_000) { next.media.value is MediaCompose.Recording }
    }

    @Test
    fun `a recorder that starts after the app left the foreground records nothing`() = runComposeUiTest {
        val c = container()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        val gate = CompletableDeferred<Unit>()
        c.test.media.testRecorder.gate = gate
        vm.startRecording()
        waitUntil("the recorder is starting", 5_000) { vm.media.value == MediaCompose.Staging }
        c.onBackgrounded()
        gate.complete(Unit)
        waitUntil("the late recorder started", 5_000) { c.test.media.testRecorder.path != null }
        val path = requireNotNull(c.test.media.testRecorder.path)
        waitUntil("and was cancelled", 5_000) { vm.media.value == MediaCompose.Idle && !File(path).exists() }
        assertEquals(false, c.test.media.testRecorder.active)
    }
}
