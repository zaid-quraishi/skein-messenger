package chat.skein.ui

import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReduceMotionTest {

    private val threeMb = 3L * 1024 * 1024
    private val fourMb = 4L * 1024 * 1024

    // --- animatedOriginalWanted: whether the original is fetched at all ------------------

    @Test
    fun `motion allowed and 3 MB or less is wanted automatically, with no tap`() {
        assertTrue(animatedOriginalWanted(reduceMotion = false, sizeBytes = threeMb, requested = false))
        assertTrue(animatedOriginalWanted(reduceMotion = false, sizeBytes = 1, requested = false))
    }

    @Test
    fun `motion allowed but over 3 MB is NOT wanted until tapped`() {
        assertFalse(animatedOriginalWanted(reduceMotion = false, sizeBytes = fourMb, requested = false))
        assertTrue(animatedOriginalWanted(reduceMotion = false, sizeBytes = fourMb, requested = true))
    }

    @Test
    fun `reduce motion never fetches automatically, of any size, until tapped`() {
        assertFalse(animatedOriginalWanted(reduceMotion = true, sizeBytes = 1, requested = false))
        assertFalse(animatedOriginalWanted(reduceMotion = true, sizeBytes = fourMb, requested = false))
        assertTrue(animatedOriginalWanted(reduceMotion = true, sizeBytes = 1, requested = true))
    }

    // --- animatedBubbleVisual: what the bubble actually draws -----------------------------

    @Test
    fun `with MotionDurationScale at 0 and no tap, an animated bubble is still with a play mark`() {
        assertEquals(
            AnimatedBubbleVisual.STILL_PLAY_MARK,
            animatedBubbleVisual(hasLocal = false, reduceMotion = true, sizeBytes = 1, requested = false),
        )
        // Even a PREVIOUSLY fetched original stays still under reduce motion until tapped —
        // "animated" is read from the row, never from whether bytes happen to be on disk.
        assertEquals(
            AnimatedBubbleVisual.STILL_PLAY_MARK,
            animatedBubbleVisual(hasLocal = true, reduceMotion = true, sizeBytes = 1, requested = false),
        )
    }

    @Test
    fun `a tap under reduce motion plays once the bytes are held`() {
        assertEquals(
            AnimatedBubbleVisual.PLAYING,
            animatedBubbleVisual(hasLocal = true, reduceMotion = true, sizeBytes = 1, requested = true),
        )
        // Tapped but not yet fetched: still the still, until the fetch lands.
        assertEquals(
            AnimatedBubbleVisual.STILL_PLAY_MARK,
            animatedBubbleVisual(hasLocal = false, reduceMotion = true, sizeBytes = 1, requested = true),
        )
    }

    @Test
    fun `motion allowed and held plays with no tap needed`() {
        assertEquals(
            AnimatedBubbleVisual.PLAYING,
            animatedBubbleVisual(hasLocal = true, reduceMotion = false, sizeBytes = fourMb, requested = false),
        )
    }

    @Test
    fun `motion allowed, not held, over 3 MB shows the size badge rather than a play mark`() {
        assertEquals(
            AnimatedBubbleVisual.STILL_BADGE,
            animatedBubbleVisual(hasLocal = false, reduceMotion = false, sizeBytes = fourMb, requested = false),
        )
    }

    @Test
    fun `motion allowed, not held, 3 MB or less is a plain still while the automatic fetch is under way`() {
        assertEquals(
            AnimatedBubbleVisual.STILL,
            animatedBubbleVisual(hasLocal = false, reduceMotion = false, sizeBytes = threeMb, requested = false),
        )
    }

    @Test
    fun `a tapped over-budget bubble drops the badge while its fetch is in flight`() {
        assertEquals(
            AnimatedBubbleVisual.STILL,
            animatedBubbleVisual(hasLocal = false, reduceMotion = false, sizeBytes = fourMb, requested = true),
        )
    }

    // --- stickerShouldPlay: the sticker bubble's own, simpler rule -------------------------

    @Test
    fun `a still sticker never plays, tapped or not, motion allowed or not`() {
        assertFalse(stickerShouldPlay(animated = false, reduceMotion = false, requested = false))
        assertFalse(stickerShouldPlay(animated = false, reduceMotion = false, requested = true))
        assertFalse(stickerShouldPlay(animated = false, reduceMotion = true, requested = true))
    }

    @Test
    fun `an animated sticker plays whenever motion is allowed`() {
        assertTrue(stickerShouldPlay(animated = true, reduceMotion = false, requested = false))
    }

    @Test
    fun `an animated sticker under reduce motion plays only once tapped`() {
        assertFalse(stickerShouldPlay(animated = true, reduceMotion = true, requested = false))
        assertTrue(stickerShouldPlay(animated = true, reduceMotion = true, requested = true))
    }

    // Decided as values: a pixel of a capture cannot say it, because `captureToImage` waits
    // for the UI to settle and the fade has finished by the time it draws.

    @Test
    fun `a newly arrived row starts clear, to fade in, and an old one is whole`() {
        assertEquals(0f, arrivalStartAlpha(arrival = true, still = false))
        assertEquals(1f, arrivalStartAlpha(arrival = false, still = false))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `with MotionDurationScale 0 a new row is fully visible on its first frame`() = runComposeUiTest(effectContext = NoMotion) {
        var still: Boolean? = null
        setContent { if (still == null) still = rememberMotionStill() }
        waitForIdle()
        assertEquals(true, still, "known in the first composition, not a frame later")
        assertEquals(1f, arrivalStartAlpha(arrival = true, still = requireNotNull(still)))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `with motion on, the first composition knows it too`() = runComposeUiTest {
        var still: Boolean? = null
        setContent { if (still == null) still = rememberMotionStill() }
        waitForIdle()
        assertEquals(false, still)
    }

    private object NoMotion : MotionDurationScale {
        override val scaleFactor: Float = 0f
    }
}
