package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class SelectionActionComposeTest {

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
                wire(1, body = "a", createdAt = iso(10, 21)),
                wire(2, body = "b", sender = HARNESS_ME, createdAt = iso(10, 22)),
                wire(3, body = "c", createdAt = iso(10, 23)),
            ),
        ).also { it.db.userQueries.upsertUser("peer", "priya", "Priya", null, null, 0L) }
    }

    @Test
    fun `Copy of two puts transcript lines on the clipboard and ends selection`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(seeded(), HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("a")).fetchSemanticsNodes().isNotEmpty() }

        // Selected newest first: the lines still come out in the transcript's order.
        bubbleWith("b").performTouchInput { longClick() }
        awaitSelected(1)
        bubbleWith("a").performClick()
        awaitSelected(2)
        onNodeWithContentDescription("Copy").performClick()
        waitUntil("copied", 5_000) { harness.clipboard.copied != null }

        assertEquals("[23/09, 10:21] Priya: a\n[23/09, 10:22] You: b", harness.clipboard.copied?.text)
        waitUntil(timeoutMillis = 5_000) { vm.selection.value.isEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Copied")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `Forward of two forwards each once, in seq order, and ends selection`() = runComposeUiTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("c")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("c").performTouchInput { longClick() }
        awaitSelected(1)
        bubbleWith("a").performClick()
        awaitSelected(2)
        onNodeWithContentDescription("Forward").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.forwarding.value != null }
        assertEquals(listOf("srv-1", "srv-3"), vm.forwarding.value, "the sources in seq order")
        waitUntil(timeoutMillis = 5_000) { vm.selection.value.isEmpty() }

        vm.toggleForwardTarget("dest")
        vm.confirmForward()
        waitUntil(timeoutMillis = 5_000) { c.pendingBodies("dest").size == 2 }
        assertEquals(listOf("a", "c"), c.pendingBodies("dest"), "one send per source, a before c")
    }

    @Test
    fun `Reply and Star each end selection`() = runComposeUiTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("a")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("a").performTouchInput { longClick() }
        awaitSelected(1)
        onNodeWithContentDescription("Reply").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.replyTo.value != null && vm.selection.value.isEmpty() }
        assertEquals("srv-1", vm.replyTo.value?.messageId)

        bubbleWith("c").performTouchInput { longClick() }
        awaitSelected(1)
        onNodeWithContentDescription("Star").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.selection.value.isEmpty() }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.single { it.localId == "srv-3" }.starred }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasContentDescription("Star")).fetchSemanticsNodes().isEmpty() }
    }

    /** The pending rows of [cid] in outbox order: the order the sends were made in. */
    private fun AppContainer.pendingBodies(cid: String): List<String> =
        db.messageQueries.messagePage(cid, Long.MAX_VALUE, 10).executeAsList()
            .mapNotNull { row ->
                db.outboxQueries.byClientIdAndOp(row.local_id, "msg.send").executeAsOneOrNull()?.let {
                    it.id to
                        row.body.orEmpty()
                }
            }
            .sortedBy { it.first }
            .map { it.second }

    private fun iso(hour: Int, minute: Int) = Instant.fromEpochMilliseconds(atLocal(hour, minute)).toString()
}
