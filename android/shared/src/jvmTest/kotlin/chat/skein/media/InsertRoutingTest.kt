package chat.skein.media

import chat.skein.platform.PixelGrid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InsertRoutingTest {

    private fun gif(header: ByteArray) = ImageSniff.of(header)

    private fun gifHeader(width: Int, height: Int, gif89a: Boolean = true): ByteArray {
        val head = ByteArray(10)
        "GIF8${if (gif89a) '9' else '7'}a".toByteArray().copyInto(head)
        head[6] = (width and 0xFF).toByte()
        head[7] = ((width shr 8) and 0xFF).toByte()
        head[8] = (height and 0xFF).toByte()
        head[9] = ((height shr 8) and 0xFF).toByte()
        return head
    }

    private fun pngHeader(alphaCapable: Boolean): ByteArray {
        val head = ByteArray(26)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(head)
        head[25] = if (alphaCapable) 6 else 2 // colour type 6 (truecolour+alpha) or 2 (truecolour, opaque)
        return head
    }

    // --- the PNG half: sniff says maybe-transparent, and a real scan decides passthrough ---

    @Test
    fun `a transparent 534x534 PNG sniffs maybe-transparent, and its scan is both transparent and sticker-shaped`() {
        assertEquals(InsertRoute.MAYBE_TRANSPARENT, gif(pngHeader(alphaCapable = true)).route())

        val argb = IntArray(4) { 0xFFAA33CC.toInt() }
        listOf(0, 1, 2, 3).forEach { argb[it] = 0x00000000 } // a 2x2 stand-in; every pixel is a corner
        val scan = PixelGrid(2, 2, argb).scanTransparency()
        assertTrue(scan.transparent)
        assertTrue(scan.stickerShaped)
        assertTrue(borderlessFor(scan, 534, 534), "at or under the 1024 px bound, sticker-shaped, is borderless")
    }

    @Test
    fun `an opaque RGBA PNG sniffs maybe-transparent (colour type alone) but its real scan is not transparent`() {
        assertEquals(InsertRoute.MAYBE_TRANSPARENT, gif(pngHeader(alphaCapable = true)).route())
        val opaque = PixelGrid(4, 4, IntArray(16) { 0xFFAA33CC.toInt() })
        val scan = opaque.scanTransparency()
        assertFalse(scan.transparent, "colour type 6 only ALLOWS alpha — the still path is decided by the real scan")
    }

    // --- the GIF half: animated is decided from the header ALONE, transparency never enters it ---

    @Test
    fun `a GIF opaque at its corners with one transparent pixel inside is animated and NOT borderless`() {
        assertEquals(
            InsertRoute.ANIMATED,
            gif(gifHeader(4, 4)).route(),
            "a GIF is always animated first — its own transparent index never routes through the scan",
        )

        val argb = IntArray(16) { 0xFF000000.toInt() }
        argb[5] = 0x00000000 // interior pixel only
        val scan = PixelGrid(4, 4, argb).scanTransparency()
        assertTrue(scan.transparent, "an interior transparent pixel is a real fact about the frame")
        assertFalse(scan.stickerShaped, "no corner is transparent, so the frame is not sticker-shaped")
        assertFalse(borderlessFor(scan, 4, 4), "animated + not sticker-shaped is never borderless")
    }

    @Test
    fun `a 3000px GIF falls back to STILL, decided from the head alone`() {
        assertEquals(InsertRoute.STILL, gif(gifHeader(3000, 200)).route())
    }

    @Test
    fun `a GIF at exactly the 2048px bound stays ANIMATED`() {
        assertEquals(InsertRoute.ANIMATED, gif(gifHeader(2048, 2048)).route())
    }
}
