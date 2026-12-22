package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SyncThreadClipTest {

    @Test
    fun `the sync thread draws nothing outside its slot`() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            Themed {
                Row(Modifier.background(Color.White)) {
                    Box(Modifier.width(48.dp).testTag("slot")) { SyncThread(ThreadState.Weaving) }
                    Box(Modifier.width(48.dp))
                }
            }
        }
        mainClock.advanceTimeBy(300)
        val slot = onNodeWithTag("slot").getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val d = density.density
        val x = ((slot.right + 4.dp).value * d).toInt()
        val band = (0 until image.height).map { image.pixel(x, it) }
        assertTrue(band.all { it.near(Color.White) }, "4dp right of the slot: ${band.distinct()}")
    }
}
