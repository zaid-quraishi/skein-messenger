package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.down
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class BubblePressTest {

    @Test
    fun `a held press leaves the page outside the rounded corner untouched`() = runComposeUiTest {
        mainClock.autoAdvance = false
        val bubble = fixtureBubble(body = "Kept this one for the wallpaper", mine = true)
        setContent {
            Themed {
                Box(Modifier.width(360.dp).background(SkeinPalette.Linen)) {
                    BubbleRow(fixtureRow(bubble), selection = RowSelection(toggle = {}))
                }
            }
        }
        mainClock.advanceTimeBy(100)
        onNodeWithTag(BubbleTags.BUBBLE).performTouchInput { down(center) }
        mainClock.advanceTimeBy(300)
        val frame = onNodeWithTag(BubbleTags.BUBBLE).getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val d = density.density
        // Mine is on the right: its top-LEFT corner is the far, fully rounded one (18dp).
        val x = (frame.left.value * d).toInt() + 1
        val y = (frame.top.value * d).toInt() + 1
        assertTrue(image.pixel(x, y).near(SkeinPalette.Linen), "outside the corner: ${image.pixel(x, y)}")
    }
}
