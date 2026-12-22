package chat.skein.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class BubbleShapeTest {

    @Test
    fun `all four run positions, both sides, both directions`() {
        for (run in RunPosition.entries) {
            for (mine in listOf(true, false)) {
                for (rtl in listOf(false, true)) {
                    val c = bubbleShape(run, mine, rtl)
                    val senderOnRight = mine != rtl
                    val senderTop = if (senderOnRight) c.topRight else c.topLeft
                    val senderBottom = if (senderOnRight) c.bottomRight else c.bottomLeft
                    val otherTop = if (senderOnRight) c.topLeft else c.topRight
                    val otherBottom = if (senderOnRight) c.bottomLeft else c.bottomRight
                    val case = "$run mine=$mine rtl=$rtl"
                    assertEquals(expectedTop(run), senderTop, "$case: sender's top corner")
                    assertEquals(expectedBottom(run), senderBottom, "$case: sender's bottom corner")
                    assertEquals(18.dp, otherTop, "$case: the far side stays round")
                    assertEquals(18.dp, otherBottom, "$case: the far side stays round")
                }
            }
        }
    }

    @Test
    fun `the tucked corner appears only on Single and Last`() {
        val tucked = RunPosition.entries.filter { run -> bubbleShape(run, mine = true, rtl = false).bottomRight == 4.dp }
        assertEquals(listOf(RunPosition.Single, RunPosition.Last), tucked)
    }

    private fun expectedTop(run: RunPosition): Dp = if (run == RunPosition.Single || run == RunPosition.First) 18.dp else 6.dp

    private fun expectedBottom(run: RunPosition): Dp = if (run == RunPosition.Single || run == RunPosition.Last) 4.dp else 6.dp
}
