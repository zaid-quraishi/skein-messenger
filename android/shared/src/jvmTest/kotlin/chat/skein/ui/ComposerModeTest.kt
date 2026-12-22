package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import chat.skein.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ComposerModeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun `the round button follows the text, the edit and the request`() {
        assertEquals(ComposerMode.Mic, composerMode(hasText = false, editing = false, attachments = true))
        assertEquals(ComposerMode.Send, composerMode(hasText = true, editing = false, attachments = true))
        assertEquals(ComposerMode.Confirm, composerMode(hasText = true, editing = true, attachments = true))
        assertEquals(ComposerMode.Confirm, composerMode(hasText = false, editing = true, attachments = false))
        assertEquals(ComposerMode.SendDisabled, composerMode(hasText = false, editing = false, attachments = false))
        assertEquals(
            ComposerMode.Send,
            composerMode(hasText = true, editing = false, attachments = false),
            "a request is answered by writing",
        )
        assertEquals(ComposerMode.SendVoice, composerMode(hasText = false, editing = false, attachments = true, voiceDraft = true))
        assertEquals(ComposerMode.Confirm, composerMode(hasText = false, editing = true, attachments = true, voiceDraft = true))
        assertEquals(ComposerMode.Send, composerMode(hasText = true, editing = false, attachments = true, voiceDraft = true))
    }

    @Test
    fun `the draft is saved while an edit is open, as the user's own draft`() = runTest {
        val c = harness.container(listOf(wire(1, body = "the old words", sender = HARNESS_ME)))
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        withContext(Dispatchers.Default) {
            val collector = launch { vm.state.collect { } }
            try {
                withTimeout(5_000) { while (vm.state.value.bubbles.isEmpty()) delay(20) }
                vm.composer.setTextAndPlaceCursorAtEnd("half-typed draft")
                vm.beginEdit(vm.state.value.bubbles.single())
                vm.saveDraft(vm.composer.text.toString()).join()
                vm.cancelEdit()
                assertEquals("half-typed draft", c.draftOf(HARNESS_CID))
            } finally {
                collector.cancel()
            }
        }
    }

    @Test
    fun `an edit leaves the draft byte-identical and saves no draft while it runs`() = runTest {
        val c = harness.container(listOf(wire(1, body = "the old words", sender = HARNESS_ME)))
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        withContext(Dispatchers.Default) {
            val collector = launch { vm.state.collect { } }
            try {
                withTimeout(5_000) { while (vm.state.value.bubbles.isEmpty()) delay(20) }
                val draft = "half-typed 🙂 draft\n"
                vm.composer.setTextAndPlaceCursorAtEnd(draft)

                vm.beginEdit(vm.state.value.bubbles.single())
                assertEquals("the old words", vm.editComposer.text.toString(), "the edit field is seeded with the body")
                vm.editComposer.setTextAndPlaceCursorAtEnd("the old words, edited")
                // What the draft effect saves while an edit runs: the main field.
                vm.saveDraft(vm.composer.text.toString()).join()
                assertEquals(draft, c.draftOf(HARNESS_CID), "the edit's text is never saved as the draft")

                vm.cancelEdit()
                assertEquals(draft, vm.composer.text.toString(), "the draft is byte-identical")
            } finally {
                collector.cancel()
            }
        }
    }

    private fun AppContainer.draftOf(cid: String): String? = db.conversationQueries.byId(cid).executeAsOneOrNull()?.draft
}
