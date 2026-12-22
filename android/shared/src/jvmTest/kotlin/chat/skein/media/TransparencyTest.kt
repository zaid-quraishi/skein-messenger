package chat.skein.media

import chat.skein.platform.PixelGrid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransparencyTest {

    private fun grid(width: Int, height: Int, argb: IntArray) = PixelGrid(width, height, argb)

    private fun opaque(width: Int, height: Int) = grid(width, height, IntArray(width * height) { 0xFF000000.toInt() })

    @Test
    fun `a fully opaque grid is neither transparent nor sticker-shaped`() {
        val scan = opaque(4, 4).scanTransparency()
        assertFalse(scan.transparent)
        assertFalse(scan.stickerShaped)
    }

    @Test
    fun `one transparent pixel anywhere makes the grid transparent`() {
        val argb = IntArray(16) { 0xFF000000.toInt() }
        argb[5] = 0x00000000 // interior pixel, alpha 0 — not a corner
        val scan = grid(4, 4, argb).scanTransparency()
        assertTrue(scan.transparent)
        assertFalse(scan.stickerShaped, "only an interior pixel is transparent, no corner is")
    }

    @Test
    fun `all four corners fully transparent is sticker-shaped`() {
        val argb = IntArray(16) { 0xFFAA33CC.toInt() }
        for (corner in listOf(0, 3, 12, 15)) argb[corner] = 0x00000000
        val scan = grid(4, 4, argb).scanTransparency()
        assertTrue(scan.transparent)
        assertTrue(scan.stickerShaped)
    }

    @Test
    fun `a corner with alpha 1 is not fully transparent, so it fails the stricter test`() {
        val argb = IntArray(16) { 0xFFAA33CC.toInt() }
        for (corner in listOf(0, 3, 12, 15)) argb[corner] = 0x01000000
        val scan = grid(4, 4, argb).scanTransparency()
        assertTrue(scan.transparent, "alpha 1 is still below 255")
        assertFalse(scan.stickerShaped, "the corner test is strictly alpha == 0")
    }

    @Test
    fun `three transparent corners and one opaque one is not sticker-shaped`() {
        val argb = IntArray(16) { 0xFFAA33CC.toInt() }
        for (corner in listOf(0, 3, 12)) argb[corner] = 0x00000000
        val scan = grid(4, 4, argb).scanTransparency()
        assertTrue(scan.transparent)
        assertFalse(scan.stickerShaped)
    }

    @Test
    fun `a 1x1 grid reads its single pixel as all four corners`() {
        val scan = grid(1, 1, intArrayOf(0x00112233)).scanTransparency()
        assertTrue(scan.transparent)
        assertTrue(scan.stickerShaped)
    }

    @Test
    fun `a zero-sized grid is neither, rather than throwing`() {
        val scan = grid(0, 0, IntArray(0)).scanTransparency()
        assertFalse(scan.transparent)
        assertFalse(scan.stickerShaped)
    }

    private val stickerShaped = TransparencyScan(transparent = true, stickerShaped = true)
    private val merelyTransparent = TransparencyScan(transparent = true, stickerShaped = false)

    @Test
    fun `sticker-shaped at or under the bound is borderless`() {
        assertTrue(borderlessFor(stickerShaped, 1024, 1024), "the bound itself is inclusive")
        assertTrue(borderlessFor(stickerShaped, 534, 534), "the Emoji Kitchen measurement")
    }

    @Test
    fun `sticker-shaped past the bound is not borderless`() {
        assertFalse(borderlessFor(stickerShaped, 1025, 1024))
        assertFalse(borderlessFor(stickerShaped, 1024, 1025), "either edge over the bound refuses it")
    }

    @Test
    fun `merely transparent — not sticker-shaped — is never borderless regardless of size`() {
        assertFalse(borderlessFor(merelyTransparent, 100, 100))
    }

    @Test
    fun `zero or negative dimensions are never borderless`() {
        assertFalse(borderlessFor(stickerShaped, 0, 0))
        assertFalse(borderlessFor(stickerShaped, -1, 500))
    }

    @Test
    fun `an opaque pixel is untouched by mid-grey compositing`() {
        val opaque = intArrayOf(0xFF224466.toInt())
        val composited = grid(1, 1, opaque).compositedOverMidGrey()
        assertEquals(opaque[0], composited.argb[0])
    }

    @Test
    fun `a fully transparent pixel composites to opaque mid-grey`() {
        val transparent = intArrayOf(0x00000000)
        val composited = grid(1, 1, transparent).compositedOverMidGrey()
        assertEquals(0xFF808080.toInt(), composited.argb[0])
    }

    @Test
    fun `a half-transparent unpremultiplied red composites toward mid-grey, not toward black or full colour`() {
        // Unpremultiplied: alpha 128, full-saturation red (0xFF, 0x00, 0x00) —
        // Bitmap.getPixels()'s own contract, not scaled by alpha.
        val halfRed = intArrayOf((128 shl 24) or (0xFF shl 16))
        val composited = grid(1, 1, halfRed).compositedOverMidGrey()
        val r = (composited.argb[0] ushr 16) and 0xFF
        val g = (composited.argb[0] ushr 8) and 0xFF
        val b = composited.argb[0] and 0xFF
        assertTrue(r in 129..254, "red must land strictly between mid-grey and full saturation, not clamp to 255: was $r")
        assertTrue(g in 1..127, "green must pick up the mid-grey contribution rather than reading black: was $g")
        assertTrue(b in 1..127, "blue must pick up the mid-grey contribution rather than reading black: was $b")
    }

    @Test
    fun `unpremultiplied white at alpha 128 composites to about mid-grey, not to opaque white`() {
        val halfWhite = intArrayOf(0x80FFFFFF.toInt())
        val composited = grid(1, 1, halfWhite).compositedOverMidGrey()
        val r = (composited.argb[0] ushr 16) and 0xFF
        val g = (composited.argb[0] ushr 8) and 0xFF
        val b = composited.argb[0] and 0xFF
        assertEquals(0xFF, (composited.argb[0] ushr 24) and 0xFF, "compositing over an opaque background must itself be opaque")
        assertTrue(r in 190..193, "expected ~191 (0xBF), was $r — 255 means the old premultiplied formula is still in use")
        assertEquals(r, g)
        assertEquals(r, b)
    }

    @Test
    fun `an empty grid is returned unchanged rather than throwing`() {
        val empty = grid(0, 0, IntArray(0))
        assertEquals(empty, empty.compositedOverMidGrey())
    }
}
