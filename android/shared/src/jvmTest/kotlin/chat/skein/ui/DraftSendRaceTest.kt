package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class DraftSendRaceTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun AppContainer.draftOf(cid: String): String? = db.conversationQueries.byId(cid).executeAsOneOrNull()?.draft

    @Test
    fun `Send takes the line out of the field at the tap`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnUiThread { vm.composer.setTextAndPlaceCursorAtEnd("on my way") }
        waitForIdle()
        onNode(hasContentDescription("Send", substring = true)).performClick()
        // Read before anything else runs: the send's own coroutine has not had a turn yet.
        assertEquals("", vm.composer.text.toString(), "the field is empty the moment Send is tapped")
        waitUntil("the line is sent", 5_000) { vm.state.value.bubbles.any { it.body == "on my way" } }
    }

    /**
     * The same race on build 3, with the field cleared at the tap (r6/draft_race_build3b.txt):
     * the save landed just before the tap, and its echo reached the screen just after it, so
     * the seed found an empty field and a stored draft and filled one with the other. A
     * screen's own save coming back is nothing to do.
     */
    @Test
    fun `the screen's own save coming back does not refill a field that was emptied`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnUiThread {
            vm.composer.setTextAndPlaceCursorAtEnd("on my way")
            runBlocking { vm.saveDraft("on my way").join() }
            // Send empties the field before the stored draft's echo reaches the screen.
            vm.composer.setTextAndPlaceCursorAtEnd("")
        }
        waitUntil("the echo arrived", 5_000) { vm.state.value.draft == "on my way" }
        waitForIdle()
        assertEquals("", vm.composer.text.toString(), "the emptied field stays empty")
    }

    /** Sending a line takes the stored draft of that line with it, in the send's own write. */
    @Test
    fun `sending the stored draft's words consumes the draft`() = runBlocking {
        val c = harness.container(listOf(wire(1, body = "hello")))
        c.conversations.setDraft(HARNESS_CID, "on my way")
        c.messages.send(HARNESS_CID, "on my way")
        assertNull(c.draftOf(HARNESS_CID), "the sent line is no longer the draft")
        c.conversations.setDraft(HARNESS_CID, "something else")
        c.messages.send(HARNESS_CID, "on my way")
        assertEquals("something else", c.draftOf(HARNESS_CID), "a different draft is not the send's")
    }

    @Test
    fun `a save that lands after the field was emptied stores nothing`() = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        try {
            staleSave()
        } finally {
            screens.closeAll() // before resetMain: the ViewModel's scope ends on Main
            Dispatchers.resetMain()
        }
    }

    private suspend fun staleSave() {
        val c = harness.container(listOf(wire(1, body = "hello")))
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        withContext(Dispatchers.Default) {
            val collector = launch { vm.state.collect { } }
            try {
                withTimeout(5_000) { while (vm.state.value.bubbles.isEmpty()) delay(20) }
                vm.composer.setTextAndPlaceCursorAtEnd("on my way")
                // The quiet period's save of the line, still in flight when Send empties the
                // field.
                vm.composer.setTextAndPlaceCursorAtEnd("")
                vm.saveDraft("on my way").join()
                assertNull(c.draftOf(HARNESS_CID), "the sent line is not stored as the draft")
            } finally {
                collector.cancel()
            }
        }
    }
}
