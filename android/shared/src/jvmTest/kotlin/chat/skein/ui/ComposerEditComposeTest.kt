package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class ComposerEditComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `one field while editing, and Back cancels the edit, not the chat`() = runComposeUiTest {
        val vm = screens.open(
            ConversationViewModel(
                runBlocking {
                    harness.container(listOf(wire(1, body = "the old words", sender = HARNESS_ME)))
                },
                HARNESS_CID,
            ),
        )
        var left = false
        setContent { harness.Screen(vm, onBack = { left = true }) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        runOnUiThread { vm.beginEdit(vm.state.value.bubbles.single()) }
        waitUntil("the Editing block shows", 5_000) {
            onAllNodes(hasText("Editing"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size, "exactly one text field")
        assertEquals(1, onAllNodes(hasText("the old words") and hasSetTextAction()).fetchSemanticsNodes().size, "and it holds the body")

        harness.back.pressBack()
        waitUntil("Back cancelled the edit", 5_000) { vm.editing.value == null }
        assertFalse(left, "the chat stays open")
    }

    @Test
    fun `a kept voice note stays in view while an edit is open`() = runComposeUiTest {
        val vm = screens.open(
            ConversationViewModel(
                runBlocking { harness.container(listOf(wire(1, body = "the old words", sender = HARNESS_ME))) },
                HARNESS_CID,
            ),
        )
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        vm.startRecording()
        waitUntil("recording", 5_000) { vm.media.value is MediaCompose.Recording }
        vm.composerMedia.onInterrupted()
        waitUntil("a voice draft waits", 5_000) {
            (vm.media.value as? MediaCompose.Draft)?.staged?.kind ==
                chat.skein.data.AttachmentKind.VOICE
        }

        runOnUiThread { vm.beginEdit(vm.state.value.bubbles.single()) }
        waitUntil("the Editing block shows", 5_000) {
            onAllNodes(hasText("Editing"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        kotlin.test.assertTrue(
            onAllNodes(
                hasContentDescription("Discard attachment") and !hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
            ).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(
                    hasContentDescription("Send attachment") and !hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
                ).fetchSemanticsNodes().isNotEmpty(),
            "the note's strip is above the edit",
        )
        kotlin.test.assertTrue(vm.media.value is MediaCompose.Draft, "and the note still waits")

        runOnUiThread { vm.cancelEdit() }
        waitUntil("the note's bar is back in the pill", 5_000) {
            onAllNodes(
                hasContentDescription("Discard attachment") and hasAnyAncestor(hasTestTag(ComposerTags.PILL)),
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
