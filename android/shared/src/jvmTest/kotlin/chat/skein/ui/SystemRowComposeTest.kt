package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SystemRowComposeTest {

    @Test
    fun `a system line sits in a chipFill pill`() = runComposeUiTest {
        val line = "Aarav Mehta created \"Goa Trip 2026\""
        setContent { Row(line) }
        onNodeWithText(line).assertExists()
        val pill = onNodeWithTag(BubbleTags.SYSTEM_PILL).getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val d = density.density
        val sample = image.pixel((pill.left.value * d).toInt() + 3, (((pill.top + pill.bottom) / 2).value * d).toInt())
        val chip = SkeinBubbleColors.Light.chipFill.compositeOver(SkeinPalette.Linen)
        assertTrue(sample.near(chip), "pill pixel $sample, chip $chip")
    }

    @Test
    fun `a long line wraps within 85 percent of the width`() = runComposeUiTest {
        val line = "Aarav Mehta changed the group description to something long enough to need two lines here"
        setContent { Row(line) }
        val pill = onNodeWithTag(BubbleTags.SYSTEM_PILL).getUnclippedBoundsInRoot()
        assertTrue(pill.right - pill.left <= (WIDTH * 0.85f).dp + 0.5.dp, "pill ${pill.right - pill.left}")
    }

    @Test
    fun `on every wallpaper, in both schemes, a system line sits in its pill and reads`() = runComposeUiTest {
        val line = "Aarav Mehta created \"Goa Trip 2026\""
        var dark by mutableStateOf(false)
        var paper by mutableStateOf(SkeinWallpapers.ALL.first())
        setContent {
            Themed(dark) {
                Box(Modifier.width(WIDTH.dp).background(wallpaperBrush(paper.stopsFor(dark)))) {
                    BubbleRow(fixtureRow(fixtureBubble(body = null, system = true, systemText = line)))
                }
            }
        }
        val failures = mutableListOf<String>()
        for (scheme in listOf(false, true)) {
            for (option in SkeinWallpapers.ALL) {
                dark = scheme
                paper = option
                waitForIdle()
                val pill = onNodeWithTag(BubbleTags.SYSTEM_PILL).getUnclippedBoundsInRoot()
                val image = onRoot().captureToImage()
                val d = density.density
                val y = (((pill.top + pill.bottom) / 2).value * d).toInt()
                val inside = image.pixel((pill.left.value * d).toInt() + 3, y)
                val page = image.pixel((pill.left.value * d).toInt() - 4, y)
                val colors = if (scheme) SkeinBubbleColors.Dark else SkeinBubbleColors.Light
                val chip = colors.chipFill.compositeOver(page)
                val ratio = contrastRatio(colors.onChip, inside)
                val where = "${if (scheme) "dark" else "light"} ${option.id}"
                if (!inside.near(chip)) failures += "$where: pill $inside, want $chip over $page"
                if (ratio < 4.5) failures += "$where: the line at ${"%.2f".format(ratio)}"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @androidx.compose.runtime.Composable
    private fun Row(line: String) = Themed {
        Box(Modifier.width(WIDTH.dp).background(SkeinPalette.Linen)) {
            BubbleRow(fixtureRow(fixtureBubble(body = null, system = true, systemText = line)))
        }
    }

    private companion object {
        const val WIDTH = 360
    }
}
