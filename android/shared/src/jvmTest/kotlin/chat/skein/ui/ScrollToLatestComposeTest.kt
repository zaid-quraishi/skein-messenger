package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class ScrollToLatestComposeTest {

    @Test
    fun `newSince counts others' messages above the mark, in one emission too`() {
        val base = fixtureRows(total = 10, unread = 0)
        val grown = fixtureRows(total = 12, unread = 0)
        assertEquals(0, newSince(base, leftBottomSeq = 10))
        assertEquals(2, newSince(grown, leftBottomSeq = 10), "two that arrive in ONE emission count 2")
        val mine = fixtureRows(total = 12, unread = 0, mineFrom = 11)
        assertEquals(0, newSince(mine, leftBottomSeq = 10), "mine never count")
        val system = grown.map { if ((it.bubble.seq ?: 0) > 10) it.copy(bubble = it.bubble.copy(system = true, senderId = null)) else it }
        assertEquals(0, newSince(system, leftBottomSeq = 10), "system rows never count")
        assertEquals(0, newSince(grown, leftBottomSeq = null), "no mark, no count")
    }

    @Test
    fun `scrolled up, two arrivals badge 2, a tap goes to the bottom and clears it, an own send goes down`() = runComposeUiTest {
        var rows by mutableStateOf(fixtureRows(total = 40, unread = 0))
        var state: LazyListState? = null
        val sent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(rows, listState, scrolledToBottom = sent)
                }
            }
        }
        waitForIdle()
        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(20) } }
        waitForIdle()
        rows = fixtureRows(total = 42, unread = 0)
        waitForIdle()
        onNodeWithTag(TranscriptTags.LATEST_BADGE, useUnmergedTree = true).assertExists()
        assertEquals("2", badgeText())

        onNodeWithTag(TranscriptTags.LATEST_BUTTON).performClick()
        waitForIdle()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex)
        assertEquals(0, onAllNodesWithTag(TranscriptTags.LATEST_BADGE, useUnmergedTree = true).fetchSemanticsNodes().size)

        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(20) } }
        waitForIdle()
        sent.tryEmit(Unit)
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex, "the own send took the list to the bottom")
    }

    @Test
    fun `opening at the divider badges the unread below`() = runComposeUiTest {
        var state: LazyListState? = null
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(fixtureRows(total = 40, unread = 20), listState)
                }
            }
        }
        waitForIdle()
        onNodeWithTag(TranscriptTags.LATEST_BUTTON).assertExists()
        // The newest 20 are unread (indices 0 to 19), and those under the screen are the
        // badge.
        val below = requireNotNull(state).layoutInfo.visibleItemsInfo.minOf { it.index }
        kotlin.test.assertTrue(below > 0, "the divider's rows reach below the screen")
        assertEquals("$below", badgeText())
    }

    @Test
    fun `reading down from the divider counts the badge down`() = runComposeUiTest {
        var state: LazyListState? = null
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(fixtureRows(total = 40, unread = 20), listState)
                }
            }
        }
        waitForIdle()
        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(2) } }
        waitForIdle()
        val badge = badgeText().toInt()
        kotlin.test.assertTrue(badge <= 2, "two unread rows at most are below the screen, the badge says $badge")
    }

    @Test
    fun `unread system lines add nothing to the badge`() = runComposeUiTest {
        var state: LazyListState? = null
        val rows = fixtureRows(total = 40, unread = 20).map { row ->
            if (row.bubble.seq in SYSTEM_SEQS) row.copy(bubble = row.bubble.copy(system = true, senderId = null)) else row
        }
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(rows, listState)
                }
            }
        }
        waitForIdle()
        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(2) } }
        waitForIdle()
        val lowest = requireNotNull(state).layoutInfo.visibleItemsInfo.minOf { it.index }
        val below = rows.take(lowest).count { !it.bubble.mine && !it.bubble.system && (it.bubble.seq ?: 0L) > UNREAD_MARK }
        assertEquals("$below", badgeText(), "only the unread messages under the screen")
    }

    @Test
    fun `unread that fit open at the bottom, and scrolling up then shows no badge`() = runComposeUiTest {
        var state: LazyListState? = null
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(fixtureRows(total = 40, unread = 3), listState)
                }
            }
        }
        waitForIdle()
        assertEquals(0, requireNotNull(state).firstVisibleItemIndex, "it rests at the bottom")
        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(20) } }
        waitForIdle()
        onNodeWithTag(TranscriptTags.LATEST_BUTTON).assertExists()
        assertEquals(0, onAllNodesWithTag(TranscriptTags.LATEST_BADGE, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `the scroll-to-latest button is round`() = runComposeUiTest {
        var state: LazyListState? = null
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    val listState = rememberLazyListState()
                    state = listState
                    FixtureTranscript(fixtureRows(total = 40, unread = 0), listState)
                }
            }
        }
        waitForIdle()
        runOnUiThread { runBlocking { requireNotNull(state).scrollToItem(20) } }
        waitForIdle()
        val button = onNodeWithTag(TranscriptTags.LATEST_BUTTON)
        val pixels = button.captureToImage().toPixelMap()
        // 2dp in and 9dp down lies inside a 14dp-cornered square and outside a 40dp circle.
        val corner = with(density) { pixels[2.dp.roundToPx(), 9.dp.roundToPx()] }
        val centre = pixels[pixels.width / 2, pixels.height / 4]
        assertNotEquals(centre, corner, "the button's edge follows a circle, not a rounded square")
    }

    @Test
    fun `floatingDayFor picks the topmost visible row's day and hides at an inline chip`() {
        val day1 = FIXTURE_AT
        val day2 = FIXTURE_AT + 86_400_000L
        // Newest first: index 0..2 are day 2 (the day break on index 2), 3..5 day 1 (break on
        // 5).
        val rows = (0..5).map { i ->
            val bubble = fixtureBubble(id = "r$i", seq = (6 - i).toLong(), createdAt = if (i <= 2) day2 else day1)
            fixtureRow(bubble).copy(
                dayBreak = if (i == 2) {
                    day2
                } else if (i == 5) {
                    day1
                } else {
                    null
                },
            )
        }
        assertEquals(day1, floatingDayFor(listOf(0, 1, 2, 3, 4), rows, topmostChipAtTop = false), "topmost is index 4, of day 1")
        assertEquals(day2, floatingDayFor(listOf(0, 1), rows, topmostChipAtTop = false))
        assertNull(floatingDayFor(listOf(0, 1, 2), rows, topmostChipAtTop = true), "its own chip is at the top")
        assertNull(floatingDayFor(emptyList(), rows, topmostChipAtTop = false))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.badgeText(): String =
        onNodeWithTag(TranscriptTags.LATEST_BADGE, useUnmergedTree = true).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("")

    private companion object {
        /** fixtureRows(total = 40, unread = 20): read up to 20. */
        const val UNREAD_MARK = 20L
        val SYSTEM_SEQS = setOf(25L, 26L)
    }
}
