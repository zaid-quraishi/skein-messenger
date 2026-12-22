package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class JumboEmojiComposeTest {

    @Test
    fun `three emoji draw at 32sp with no bubble fill behind them`() = runComposeUiTest {
        val bubble = fixtureBubble(body = "😂😂😂")
        setContent {
            Themed {
                Box(Modifier.width(360.dp).background(SkeinPalette.Linen)) {
                    BubbleRow(fixtureRow(bubble, jumbo = 3))
                }
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        onNodeWithText(
            "😂😂😂",
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        assertEquals(32.sp, results.single().layoutInput.style.fontSize)

        val frame = onNodeWithTag(BubbleTags.BUBBLE).getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val x = ((frame.left + 8.dp).value * density.density).toInt()
        val y = ((frame.bottom - 3.dp).value * density.density).toInt()
        assertTrue(image.pixel(x, y).near(SkeinPalette.Linen), "the page shows through: ${image.pixel(x, y)}")
    }

    @Test
    fun `my own sticker's time sits in a pill of the sent fill, with the read tick in tickRead`() = runComposeUiTest {
        val bubble = fixtureBubble(
            body = null,
            mine = true,
            type = "sticker",
            tick = Tick.Read,
            sticker = BubbleSticker(stickerId = "stk-1", width = 160, height = 160, emoji = "😀"),
        )
        setContent {
            Themed {
                Box(Modifier.width(360.dp).background(SkeinPalette.Linen)) {
                    BubbleRow(fixtureRow(bubble))
                }
            }
        }
        val pill = onNodeWithTag(BubbleTags.META_PILL, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val d = density.density
        val inside = image.pixel(((pill.left.value) * d).toInt() + 3, (((pill.top + pill.bottom) / 2).value * d).toInt())
        assertTrue(inside.near(SkeinBubbleColors.Light.mineFill), "the pill is the sent fill: $inside")

        val tick = onNodeWithTag(BubbleTags.TICK, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val tickPixels = (tick.left.value * d).toInt() until (tick.right.value * d).toInt()
        val rows = (tick.top.value * d).toInt() until (tick.bottom.value * d).toInt()
        val found = tickPixels.any { px -> rows.any { py -> image.pixel(px, py).near(SkeinBubbleColors.Light.tickRead, 12f / 255f) } }
        assertTrue(found, "the read tick draws in tickRead")
    }
}
