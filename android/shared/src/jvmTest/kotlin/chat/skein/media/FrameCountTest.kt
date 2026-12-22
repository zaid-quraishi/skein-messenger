package chat.skein.media

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [gifFrameCount]/[webpFrameCount] on their own bytes — no `MediaEncoder`, no file, no
 * Android, [ImageSniffTest]'s own reason for the same shape of fixture helpers.
 */
class FrameCountTest {

    @Test
    fun `a one-frame GIF89a counts exactly one frame`() {
        assertEquals(1, gifFrameCount(gif(frames = 1)))
    }

    @Test
    fun `a two-frame GIF89a counts exactly two frames`() {
        assertEquals(2, gifFrameCount(gif(frames = 2)))
    }

    @Test
    fun `a GIF with a graphic control extension ahead of each frame still counts frames, not extensions`() {
        assertEquals(2, gifFrameCount(gif(frames = 2, graphicControl = true)))
    }

    @Test
    fun `a global colour table is skipped rather than mistaken for frame data`() {
        assertEquals(1, gifFrameCount(gif(frames = 1, globalColorTable = true)))
    }

    @Test
    fun `junk that never starts with a valid screen descriptor counts zero, not a crash`() {
        assertEquals(0, gifFrameCount(ByteArray(20) { 0xAB.toByte() }))
    }

    @Test
    fun `a GIF truncated right after its first frame counts one frame rather than throwing`() {
        val oneFrame = gif(frames = 1) // header + logical screen descriptor + exactly one frame, no trailer
        assertEquals(1, gifFrameCount(oneFrame.copyOf(oneFrame.size - 1))) // drop the trailer too
    }

    @Test
    fun `a one-frame animated WebP counts exactly one frame`() {
        assertEquals(1, webpFrameCount(webp(frames = 1)))
    }

    @Test
    fun `a two-frame animated WebP counts exactly two frames`() {
        assertEquals(2, webpFrameCount(webp(frames = 2)))
    }

    @Test
    fun `a still (non-VP8X) WebP counts zero frames`() {
        assertEquals(0, webpFrameCount(webpSimple("VP8 ")))
    }

    @Test
    fun `a non-WebP RIFF counts zero rather than crashing`() {
        assertEquals(0, webpFrameCount(ByteArray(20) { 0xCD.toByte() }))
    }

    // --- fixtures ------------------------------------------------------------------------

    private fun ascii(s: String) = s.map { it.code.toByte() }.toByteArray()

    private fun u16le(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun u24le(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte())

    private fun u32le(v: Int) =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())

    /**
     * A minimal but structurally real GIF89a: an optional global colour table, [frames] image
     * descriptors (each one sub-block of image data), an optional graphic control extension
     * ahead of each frame, and a trailer.
     */
    private fun gif(
        frames: Int,
        width: Int = 4,
        height: Int = 4,
        graphicControl: Boolean = false,
        globalColorTable: Boolean = false,
    ): ByteArray {
        val out = mutableListOf<Byte>()
        out += ascii("GIF89a").toList()
        out += u16le(width).toList()
        out += u16le(height).toList()
        out += (if (globalColorTable) 0x80 else 0x00).toByte() // packed: GCT flag + table size 0 (2 colours)
        out += 0 // background colour index
        out += 0 // pixel aspect ratio
        if (globalColorTable) {
            repeat(3 * 2) { out += 0x11 } // a 2-colour global colour table
        }
        repeat(frames) {
            if (graphicControl) {
                out += 0x21 // extension introducer
                out += 0xF9.toByte() // graphic control label
                out += 4 // block size
                out += byteArrayOf(0, 0, 0, 0).toList() // disposal/transparency, delay, transparent index
                out += 0 // sub-block terminator
            }
            out += 0x2C // image separator
            out += u16le(0).toList() // left
            out += u16le(0).toList() // top
            out += u16le(width).toList()
            out += u16le(height).toList()
            out += 0x00 // packed: no local colour table, not interlaced
            out += 2 // LZW minimum code size
            out += 3 // one sub-block, 3 bytes
            out += byteArrayOf(0x01, 0x02, 0x03).toList()
            out += 0 // sub-block terminator
        }
        out += 0x3B // trailer
        return out.toByteArray()
    }

    /**
     * A minimal but structurally real VP8X/ANIM/ANMF WebP: [frames] ANMF chunks, each one a
     * fixed-size opaque payload the counter never has to parse inside.
     */
    private fun webp(frames: Int, width: Int = 8, height: Int = 8): ByteArray {
        val body = mutableListOf<Byte>()
        body += ascii("WEBP").toList()

        // VP8X: flags (ANIM bit set), 3 reserved bytes, canvas width-1/height-1 (24-bit LE).
        body += ascii("VP8X").toList()
        body += u32le(10).toList()
        body += (0x02).toByte() // ANIM bit
        body += byteArrayOf(0, 0, 0).toList()
        body += u24le(width - 1).toList()
        body += u24le(height - 1).toList()

        // ANIM: background colour (4 bytes) + loop count (2 bytes).
        body += ascii("ANIM").toList()
        body += u32le(6).toList()
        body += byteArrayOf(0, 0, 0, 0, 0, 0).toList()

        repeat(frames) {
            // ANMF payload: frame X/Y (3 bytes each, x2), width-1/height-1 (3 bytes each, x2),
            // duration (3 bytes), one flags byte, then 8 bytes of opaque "nested chunk" data —
            // this counter never looks inside an ANMF payload, only past it by its own size.
            val payload = mutableListOf<Byte>()
            payload += u24le(0).toList() // frame X
            payload += u24le(0).toList() // frame Y
            payload += u24le(width - 1).toList()
            payload += u24le(height - 1).toList()
            payload += u24le(100).toList() // duration
            payload += 0 // flags
            payload += ByteArray(8).toList() // nested chunk placeholder
            body += ascii("ANMF").toList()
            body += u32le(payload.size).toList()
            body += payload
        }

        val out = mutableListOf<Byte>()
        out += ascii("RIFF").toList()
        out += u32le(body.size).toList()
        out += body
        return out.toByteArray()
    }

    private fun webpSimple(fourCc: String): ByteArray {
        val out = mutableListOf<Byte>()
        out += ascii("RIFF").toList()
        out += u32le(12).toList()
        out += ascii("WEBP").toList()
        out += ascii(fourCc).toList()
        out += u32le(0).toList()
        return out.toByteArray()
    }
}
