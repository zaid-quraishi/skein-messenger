package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DeleteConfirmComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun seeded(): AppContainer = runBlocking {
        harness.container(
            listOf(
                wire(1, body = "one of mine", sender = HARNESS_ME),
                wire(2, body = "another of mine", sender = HARNESS_ME),
                wire(3, body = "theirs"),
            ),
        )
    }

    @Test
    fun `Delete asks, Cancel deletes nothing, and confirming deletes each selected message once`() = runComposeUiTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("one of mine")).fetchSemanticsNodes().isNotEmpty() }
        // My own messages are keyed by the client id they were sent with.
        val mine = vm.state.value.bubbles.filter { it.mine }.map { it.localId }
        assertEquals(2, mine.size)

        bubbleWith("one of mine").performTouchInput { longClick() }
        awaitSelected(1)
        bubbleWith("another of mine").performClick()
        awaitSelected(2)
        onNodeWithContentDescription("Delete").performClick()
        waitForIdle()

        onNodeWithText("Delete 2 messages?").assertExists()
        onNodeWithText("It will be deleted for everyone in this chat.").assertExists()
        assertEquals(0, c.deletes(), "nothing is deleted until confirmed")

        onNodeWithText("Cancel").performClick()
        waitForIdle()
        assertEquals(0, onAllNodes(hasText("Delete 2 messages?")).fetchSemanticsNodes().size)
        assertEquals(0, c.deletes(), "Cancel deletes nothing")

        onNodeWithContentDescription("Delete").performClick()
        onNodeWithTag(DeleteConfirmTags.CONFIRM).assertTextEquals("Delete for everyone").performClick()
        waitUntil(timeoutMillis = 5_000) { c.deletes() == 2 }
        mine.forEach { assertEquals(1, c.deletesOf(it), "one delete for $it") }
        waitUntil(timeoutMillis = 5_000) { vm.selection.value.isEmpty() }
    }

    @Test
    fun `a failed message's inline Delete asks about an unsent message`() = runComposeUiTest {
        val c = seeded()
        val failed = runBlocking { c.messages.send(HARNESS_CID, "never left") }
        c.db.outboxQueries.failSendFor("refused", failed)
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.any { it.localId == failed && it.sendState == SendState.Failed } }
        waitForIdle()

        onNodeWithText("Delete").performClick()
        waitForIdle()
        onNodeWithText("Delete this unsent message?").assertExists()
        assertEquals(0, onAllNodes(hasText("It will be deleted for everyone in this chat.")).fetchSemanticsNodes().size)
        assertTrue(vm.state.value.bubbles.any { it.localId == failed }, "still there until confirmed")

        onNodeWithTag(DeleteConfirmTags.CONFIRM).assertTextEquals("Delete").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.none { it.localId == failed } }
    }

    private fun AppContainer.deletes(): Int = listOf("mine-1", "mine-2", "srv-3").sumOf { deletesOf(it) }

    private fun AppContainer.deletesOf(localId: String): Int = db.outboxQueries.byClientIdAndOp(localId, "msg.delete").executeAsList().size
}
