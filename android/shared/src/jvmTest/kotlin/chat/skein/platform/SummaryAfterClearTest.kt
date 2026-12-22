package chat.skein.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class SummaryAfterClearTest {

    @Test
    fun `clearing ids that have no notification does nothing`() {
        assertEquals(SummaryAfterClear.NoOp, summaryAfterClear(active = setOf(2), cleared = setOf(1, 3)))
    }

    @Test
    fun `clearing the last children cancels the summary`() {
        assertEquals(SummaryAfterClear.CancelSummary, summaryAfterClear(active = setOf(1, 2), cleared = setOf(1, 2, 3)))
    }

    @Test
    fun `clearing some of several re-posts the summary once`() {
        assertEquals(SummaryAfterClear.Repost, summaryAfterClear(active = setOf(1, 2, 3), cleared = setOf(1, 9)))
    }

    @Test
    fun `with no children at all any stray summary is cancelled`() {
        assertEquals(SummaryAfterClear.CancelSummary, summaryAfterClear(active = emptySet(), cleared = setOf(1)))
    }
}
