package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import chat.skein.resources.Res
import chat.skein.resources.header_last_seen_today
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class)
class HeaderSubtitleTest {

    @Test
    fun `a long last-seen line is never cut at 106dp`() = runComposeUiTest {
        var layout: TextLayoutResult? = null
        setContent {
            Themed { Box(Modifier.width(SUBTITLE_ROOM)) { HeaderSubtitle("last seen yesterday at 21:10", Color.Gray) { layout = it } } }
        }
        waitForIdle()
        assertWhole(assertNotNull(layout))
    }

    @Test
    fun `the Hindi last-seen line is never cut at 106dp`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("hi"))
        try {
            runComposeUiTest {
                var layout: TextLayoutResult? = null
                setContent {
                    Themed {
                        Box(Modifier.width(SUBTITLE_ROOM)) {
                            HeaderSubtitle(stringResource(Res.string.header_last_seen_today, "15:32"), Color.Gray) { layout = it }
                        }
                    }
                }
                waitForIdle()
                assertWhole(assertNotNull(layout))
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    @Test
    fun `under reduce motion the long line stays still and whole`() = runComposeUiTest(effectContext = NoMotion) {
        mainClock.autoAdvance = false
        var layout: TextLayoutResult? = null
        setContent {
            Themed {
                Box(Modifier.width(SUBTITLE_ROOM).background(Color.White)) {
                    HeaderSubtitle("last seen yesterday at 21:10", Color.Black) { layout = it }
                }
            }
        }
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        val early = onRoot().captureToImage().toPixelMap()
        mainClock.advanceTimeBy(3_000)
        val late = onRoot().captureToImage().toPixelMap()
        var moved = 0
        for (x in 0 until early.width) for (y in 0 until early.height) if (early[x, y] != late[x, y]) moved++
        assertEquals(0, moved, "pixels that moved in three seconds")
        val laid = assertNotNull(layout)
        assertEquals(laid.layoutInput.text.length, laid.getLineEnd(laid.lineCount - 1, visibleEnd = true), "every character is laid out")
    }

    /**
     * The same promise at the largest text size Android offers, where two lines are not
     * enough.
     */
    @Test
    fun `under reduce motion the line is whole at a large font scale too`() = runComposeUiTest(effectContext = NoMotion) {
        var layout: TextLayoutResult? = null
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                Themed { Box(Modifier.width(SUBTITLE_ROOM)) { HeaderSubtitle("last seen yesterday at 21:10", Color.Gray) { layout = it } } }
            }
        }
        waitForIdle()
        val laid = assertNotNull(layout)
        assertEquals(laid.layoutInput.text.length, laid.getLineEnd(laid.lineCount - 1, visibleEnd = true), "every character is laid out")
    }

    private object NoMotion : MotionDurationScale {
        override val scaleFactor: Float = 0f
    }

    /**
     * Every character of the line is laid out: none is cut or ellipsized. Skiko answers
     * `isLineEllipsized` false for a line it did ellipsize, so the visible end is what is
     * read.
     */
    private fun assertWhole(layout: TextLayoutResult) {
        val shown = layout.getLineEnd(0, visibleEnd = true)
        assertEquals(layout.layoutInput.text.length, shown, "the line is cut after $shown characters: ${layout.layoutInput.text}")
        assertFalse(layout.hasVisualOverflow, "nothing overflows the laid-out line")
    }

    private companion object {
        /**
         * What a 360dp phone leaves the subtitle beside the back arrow, the avatar and two
         * call buttons.
         */
        val SUBTITLE_ROOM = 106.dp
    }
}
