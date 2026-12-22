package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReadThroughUnreadComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    /** The seqs of every bubble on screen now. */
    private fun ComposeUiTest.visibleLines(): Set<Int> {
        val root = onRoot().fetchSemanticsNode().boundsInRoot
        return onAllNodes(hasTestTag(BubbleTags.BUBBLE)).fetchSemanticsNodes()
            .filter { it.boundsInRoot.bottom > root.top && it.boundsInRoot.top < root.bottom }
            .mapNotNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
                    ?.let { LINE.find(it)?.groupValues?.get(1)?.toInt() }
            }
            .toSet()
    }

    /**
     * A slow drag up by [fraction] of the screen that holds before lifting, so nothing flings.
     */
    private fun ComposeUiTest.readOn(fraction: Float) {
        onRoot().performTouchInput {
            val from = Offset(width / 2f, height * 0.75f)
            down(from)
            repeat(STEPS) { i ->
                advanceEventTime(FRAME_MS)
                moveTo(from - Offset(0f, height * fraction * (i + 1) / STEPS))
            }
            advanceEventTime(HOLD_MS)
            up()
        }
        waitForIdle()
    }

    @Test
    fun `reading down from the first of 400 unread shows every one of them`() = runComposeUiTest {
        val c = runBlocking { harness.container((1..TOTAL).map { wire(it.toLong()) }) }
        runBlocking {
            c.write.write {
                c.db.conversationQueries.applyBatchCounters(TOTAL.toLong(), TOTAL.toLong(), 0L, HARNESS_CID)
                c.db.conversationQueries.setLocalReadSeq(READ.toLong(), HARNESS_CID)
            }
        }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil("the first unread shows", 10_000) { (READ + 1) in visibleLines() }
        val seen = mutableSetOf<Int>()
        seen += visibleLines()
        var swipes = 0
        while (TOTAL !in seen && swipes < MAX_SWIPES) {
            readOn(STEP_FRACTION)
            // The next window may arrive a frame later; take what is on screen once it
            // settles.
            waitUntil("the list settled", 5_000) { visibleLines().isNotEmpty() }
            seen += visibleLines()
            swipes++
        }
        val missing = ((READ + 1)..TOTAL).filter { it !in seen }
        assertEquals(emptyList(), missing, "unread messages the reader never saw")
    }

    @Test
    fun `a marker read late still opens the chat at its first unread`() = runComposeUiTest {
        val c = runBlocking { harness.container((1..TOTAL).map { wire(it.toLong()) }) }
        runBlocking {
            c.write.write {
                c.db.conversationQueries.applyBatchCounters(TOTAL.toLong(), TOTAL.toLong(), 0L, HARNESS_CID)
                c.db.conversationQueries.setLocalReadSeq(READ.toLong(), HARNESS_CID)
            }
        }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val vm = screens.open(
            ConversationViewModel(c, HARNESS_CID, markerSource = {
                gate.await()
                readUnreadMarker(c, HARNESS_CID)
            }),
        )
        setContent { harness.Screen(vm) }
        // The first page, had it been let run, draws in this second.
        runCatching { waitUntil("a first page", 1_000) { visibleLines().isNotEmpty() } }
        gate.complete(Unit)
        waitUntil("the first unread shows", 5_000) { (READ + 1) in visibleLines() }
        waitForIdle()
        assertTrue(1 !in visibleLines(), "not the start of history: ${visibleLines()}")
        assertTrue((READ + 1) in visibleLines(), "and the first unread stays: ${visibleLines()}")
    }

    @Test
    fun `a send from a chat opened at its divider lands on the reply`() = runComposeUiTest {
        val c = runBlocking { harness.container((1..SEND_TOTAL).map { wire(it.toLong()) }) }
        runBlocking {
            c.write.write {
                c.db.conversationQueries.applyBatchCounters(SEND_TOTAL.toLong(), SEND_TOTAL.toLong(), 0L, HARNESS_CID)
                c.db.conversationQueries.setLocalReadSeq(READ.toLong(), HARNESS_CID)
            }
        }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil("the first unread shows", 10_000) { (READ + 1) in visibleLines() }

        runOnUiThread { vm.composer.setTextAndPlaceCursorAtEnd("my own reply") }
        waitUntil("the send button", 5_000) { onAllNodes(hasContentDescription(SEND)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithContentDescription(SEND).performClick()

        waitUntil("the reply is on screen", 10_000) { replyOnScreen() }
        assertTrue(SEND_TOTAL in visibleLines() || replyOnScreen(), "the list is at the newest rows")
    }

    /** Whether the bubble holding "my own reply" is inside the screen's bounds. */
    private fun ComposeUiTest.replyOnScreen(): Boolean {
        val root = onRoot().fetchSemanticsNode().boundsInRoot
        return onAllNodes(hasTestTag(BubbleTags.BUBBLE) and hasText("my own reply", substring = true)).fetchSemanticsNodes()
            .any { it.boundsInRoot.bottom > root.top && it.boundsInRoot.top < root.bottom }
    }

    private companion object {
        const val SEND_TOTAL = 200
        const val SEND = "Send — hold to schedule"
        const val TOTAL = 450
        const val READ = 50
        const val STEPS = 12
        const val FRAME_MS = 16L
        const val HOLD_MS = 200L
        const val STEP_FRACTION = 0.45f
        const val MAX_SWIPES = 200
        val LINE = Regex("line (\\d+)")
    }
}
