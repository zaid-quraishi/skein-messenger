package chat.skein.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImageSniffTest {

    @Test
    fun `GIF87a is animated at its logical screen, and routes as animated under the 2048 px bound`() {
        val head = gif("87a", width = 800, height = 600)
        val result = ImageSniff.of(head)
        assertEquals(SniffedFormat.GIF, result.format)
        assertTrue(result.animated)
        assertFalse(result.alphaCapable, "a GIF's own transparent index never reaches the PNG/WebP transparency scan")
        assertEquals(800, result.canvasWidth)
        assertEquals(600, result.canvasHeight)
        assertEquals(InsertRoute.ANIMATED, result.route())
    }

    @Test
    fun `GIF89a reads the same as GIF87a`() {
        val result = ImageSniff.of(gif("89a", width = 320, height = 240))
        assertEquals(SniffedFormat.GIF, result.format)
        assertTrue(result.animated)
        assertEquals(InsertRoute.ANIMATED, result.route())
    }

    @Test
    fun `a GIF over the 2048 px bound falls back to STILL, decided from the head alone`() {
        val result = ImageSniff.of(gif("89a", width = 3000, height = 2000))
        assertTrue(result.animated, "the header still says it animates — only the ROUTE downgrades")
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `an animated WebP reads its VP8X anim bit and canvas`() {
        val head = webpVp8x(width = 1024, height = 768, animated = true, alpha = false)
        val result = ImageSniff.of(head)
        assertEquals(SniffedFormat.WEBP, result.format)
        assertTrue(result.animated)
        assertFalse(result.alphaCapable)
        assertEquals(1024, result.canvasWidth)
        assertEquals(768, result.canvasHeight)
        assertEquals(InsertRoute.ANIMATED, result.route())
    }

    @Test
    fun `a VP8X WebP with the alpha bit but not the anim bit is maybe-transparent, not animated`() {
        val result = ImageSniff.of(webpVp8x(width = 512, height = 512, animated = false, alpha = true))
        assertFalse(result.animated)
        assertTrue(result.alphaCapable)
        assertEquals(InsertRoute.MAYBE_TRANSPARENT, result.route())
    }

    @Test
    fun `a still lossy WebP with no VP8X container is neither animated nor alpha-capable`() {
        val result = ImageSniff.of(webpSimple("VP8 "))
        assertEquals(SniffedFormat.WEBP, result.format)
        assertFalse(result.animated)
        assertFalse(result.alphaCapable)
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `a lossless VP8L WebP is maybe-transparent by its stream alone, with no bit-packed header read`() {
        val result = ImageSniff.of(webpSimple("VP8L"))
        assertFalse(result.animated)
        assertTrue(result.alphaCapable)
        assertEquals(InsertRoute.MAYBE_TRANSPARENT, result.route())
    }

    @Test
    fun `a PNG with an alpha-capable colour type is maybe-transparent`() {
        // Colour type 6: truecolour + alpha.
        val result = ImageSniff.of(png(colourType = 6))
        assertEquals(SniffedFormat.PNG, result.format)
        assertTrue(result.alphaCapable)
        assertEquals(InsertRoute.MAYBE_TRANSPARENT, result.route())
    }

    @Test
    fun `an indexed PNG is maybe-transparent too — a palette may carry a tRNS entry`() {
        assertTrue(ImageSniff.of(png(colourType = 3)).alphaCapable)
    }

    @Test
    fun `an opaque truecolour PNG routes straight to STILL`() {
        // Colour type 2: truecolour, no alpha channel.
        val result = ImageSniff.of(png(colourType = 2))
        assertFalse(result.alphaCapable)
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `JPEG is STILL, and reads no canvas — the 2048 px rule does not apply to it`() {
        val result = ImageSniff.of(jpeg())
        assertEquals(SniffedFormat.JPEG, result.format)
        assertFalse(result.animated)
        assertFalse(result.alphaCapable)
        assertEquals(null, result.canvasWidth)
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `HEIC is an ISOBMFF image brand and routes as STILL, not VIDEO`() {
        val result = ImageSniff.of(isoBmff("heic"))
        assertEquals(SniffedFormat.HEIC, result.format)
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `MP4 is an ISOBMFF video brand and routes as VIDEO`() {
        val result = ImageSniff.of(isoBmff("isom"))
        assertEquals(SniffedFormat.MP4, result.format)
        assertEquals(InsertRoute.VIDEO, result.route())
    }

    @Test
    fun `AVIF is an ISOBMFF image brand and routes as STILL, not UNSUPPORTED`() {
        val result = ImageSniff.of(isoBmff("avif"))
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `an uncommon ISOBMFF major brand that is not HEIC or AVIF still routes as VIDEO`() {
        val result = ImageSniff.of(isoBmff("iso6"))
        assertEquals(SniffedFormat.MP4, result.format)
        assertEquals(InsertRoute.VIDEO, result.route())
    }

    @Test
    fun `BMP's two-byte signature is recognised and routes as STILL`() {
        val result = ImageSniff.of(bmp())
        assertEquals(InsertRoute.STILL, result.route())
    }

    @Test
    fun `junk matches no signature and is UNSUPPORTED`() {
        val head = ByteArray(32) { 0xAB.toByte() }
        val result = ImageSniff.of(head)
        assertEquals(SniffedFormat.OTHER, result.format)
        assertEquals(InsertRoute.UNSUPPORTED, result.route())
    }

    @Test
    fun `a head shorter than any signature is junk rather than a crash`() {
        assertEquals(SniffedFormat.OTHER, ImageSniff.of(ByteArray(2)).format)
        assertEquals(SniffedFormat.OTHER, ImageSniff.of(ByteArray(0)).format)
    }

    // --- fixtures ------------------------------------------------------------------------

    private fun padded(vararg chunks: ByteArray): ByteArray {
        val out = ByteArray(HEAD_SIZE)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(out, pos)
            pos += chunk.size
        }
        return out
    }

    private fun ascii(s: String) = s.map { it.code.toByte() }.toByteArray()

    private fun u16le(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun u24le(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte())

    private fun u32be(v: Int) =
        byteArrayOf(((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun gif(version: String, width: Int, height: Int): ByteArray = padded(
        ascii("GIF$version"),
        u16le(width),
        u16le(height),
        byteArrayOf(0, 0, 0), // packed fields, background index, pixel aspect ratio
    )

    private fun webpVp8x(width: Int, height: Int, animated: Boolean, alpha: Boolean): ByteArray {
        var flags = 0
        if (animated) flags = flags or 0x02
        if (alpha) flags = flags or 0x10
        return padded(
            ascii("RIFF"),
            u32be(0),
            ascii("WEBP"),
            ascii("VP8X"),
            u32be(10), // VP8X chunk payload size
            byteArrayOf(flags.toByte(), 0, 0, 0),
            u24le(width - 1),
            u24le(height - 1),
        )
    }

    private fun webpSimple(fourCc: String): ByteArray = padded(
        ascii("RIFF"),
        u32be(0),
        ascii("WEBP"),
        ascii(fourCc),
        u32be(0),
    )

    private fun png(colourType: Int): ByteArray = padded(
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        u32be(13),
        ascii("IHDR"),
        u32be(100), // width
        u32be(100), // height
        byteArrayOf(8, colourType.toByte(), 0, 0, 0),
    )

    private fun jpeg(): ByteArray = padded(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))

    private fun isoBmff(brand: String): ByteArray = padded(u32be(0x18), ascii("ftyp"), ascii(brand), u32be(0))

    private fun bmp(): ByteArray = padded(ascii("BM"), u32be(0), u32be(0), u32be(54))

    private companion object {
        const val HEAD_SIZE = 32
    }
}
