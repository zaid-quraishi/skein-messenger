package chat.skein.media

import chat.skein.platform.PixelGrid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The one test that makes owning the encoder better than importing it.
 *
 * A wrong DCT produces a blur that looks entirely plausible and simply does not match the
 * image. Nothing else in this codebase would notice: the bubble renders, the string passes the
 * server's base83 regex, the length is right, and the only symptom is that the smudge behind a
 * photo is the wrong smudge.
 */
class BlurHashTest {

    // --- reference vectors ---------------------------------------------------

    @Test
    fun `matches the reference for a solid white image`() {
        assertEquals("L9TSUA~qfQ~q~qoffQoffQfQfQfQ", BlurHash.encode(solid(WHITE)))
    }

    @Test
    fun `matches the reference for a solid black image`() {
        assertEquals("L00000fQfQfQfQfQfQfQfQfQfQfQ", BlurHash.encode(solid(BLACK)))
    }

    @Test
    fun `matches the reference for a solid red image`() {
        assertEquals("L9TI:j|cfQ|c|co1fQo1fQfQfQfQ", BlurHash.encode(solid(RED)))
    }

    /**
     * Mid-grey is the vector that catches a 2.2-gamma approximation standing in for the
     * piecewise sRGB curve: the two agree at both ends and are furthest apart here.
     */
    @Test
    fun `matches the reference for mid grey`() {
        assertEquals("L1Eyb[~qfQ~q~qoffQoffQfQfQfQ", BlurHash.encode(solid(0x808080)))
    }

    @Test
    fun `matches the reference for solid green and solid blue`() {
        assertEquals("L909dghVfQhVhVf%fQf%fQfQfQfQ", BlurHash.encode(solid(0x00FF00)))
        assertEquals("L90036fZfQfZfZfSfQfSfQfQfQfQ", BlurHash.encode(solid(0x0000FF)))
    }

    /**
     * The vector that matters most, and the reason it is a separate test with its own name. A
     * solid colour has no negative AC term, so it encodes identically whether the quantised
     * maximum is taken over absolute values or signed ones — and that is the one place the
     * published reference implementations disagree with each other. C and Swift use `fabsf`;
     * the TypeScript port's `Math.max(...val)` does not, and produces a different hash for most
     * photographs, including the reference project's own published `pic2.png` vector.
     */
    @Test
    fun `matches the reference for a black-and-white vertical split, taking the maximum over absolute AC values`() {
        val argb = IntArray(GRID * GRID) { i -> opaque(if (i % GRID >= GRID / 2) WHITE else BLACK) }
        assertEquals("L~Lqe900Rj-;ofWBayj[fQfQfQfQ", BlurHash.encode(PixelGrid(GRID, GRID, argb)))
    }

    /** Non-default component counts, over grids small enough to check by hand. */
    @Test
    fun `matches the reference at component counts other than 4x3`() {
        val rgbw = PixelGrid(2, 2, intArrayOf(opaque(RED), opaque(0x00FF00), opaque(0x0000FF), opaque(WHITE)))
        assertEquals("A~Lqe9|l~h|c", BlurHash.encode(rgbw, componentsX = 2, componentsY = 2))
        assertEquals("K~Lqe9|ldL~h|c_XfH|T|c", BlurHash.encode(rgbw, componentsX = 3, componentsY = 3))
        assertEquals("00TI:j", BlurHash.encode(solid(RED), componentsX = 1, componentsY = 1))
        assertEquals("A9TI:j|c|co1", BlurHash.encode(solid(RED), componentsX = 2, componentsY = 2))
        assertEquals("K9TI:j|cfQ|co1fQfQfQfQ", BlurHash.encode(solid(RED), componentsX = 3, componentsY = 3))
    }

    /**
     * A 3×1 and a 1×3 image built from the same three pixels. They differ only in the order
     * the AC coefficients come out, so an x/y transposition in the basis loop — the single
     * easiest way to produce a wrong DCT that still looks like a blur — swaps these two
     * answers and nothing else in this file would notice.
     */
    @Test
    fun `matches the reference for a row and its column, which differ only by transposition`() {
        val pixels = intArrayOf(opaque(RED), opaque(0x00FF00), opaque(0x0000FF))
        assertEquals("K~H_=B}}_%~q}}_%~q}}_%", BlurHash.encode(PixelGrid(3, 1, pixels), 3, 3))
        assertEquals("K~H_=B~q~q}}}}}}_%_%_%", BlurHash.encode(PixelGrid(1, 3, pixels), 3, 3))
    }

    // --- the header, decoded by hand -----------------------------------------

    /**
     * `(x - 1) + (y - 1) * 9`, so 4×3 is 3 + 18 = 21, and character 21 of the base83 alphabet
     * is `L`.
     */
    @Test
    fun `the size flag encodes the component counts`() {
        assertEquals('L', BlurHash.encode(solid(WHITE))[0])
        assertEquals('A', BlurHash.encode(solid(WHITE), componentsX = 2, componentsY = 2)[0])
        assertEquals('0', BlurHash.encode(solid(WHITE), componentsX = 1, componentsY = 1)[0])
    }

    /**
     * Characters 2..5 are the DC term: the average colour, round-tripped through linear light.
     * For a solid image that is exactly the input colour — `linearTosRGB` inverts
     * `sRGBToLinear` without loss for all 256 channel values, checked exhaustively — which
     * makes this an end-to-end check of the sRGB curve, the DC normalisation and the base83
     * writer, against a value derived from nothing but the input.
     *
     * Run over the whole 0..255 range rather than a handful of colours because the two
     * plausible wrong curves (a flat 2.2 gamma, and rounding instead of truncating `x+0.5`)
     * both agree with the correct one at the ends and only diverge in the middle.
     */
    @Test
    fun `the DC term is exactly the average colour, for every channel value`() {
        for (level in 0..255) {
            val grey = (level shl 16) or (level shl 8) or level
            assertEquals(grey, dcOf(BlurHash.encode(solid(grey, edge = 8))), "grey level $level")
        }
        assertEquals(0x336699, dcOf(BlurHash.encode(solid(0x336699))))
    }

    /** Alpha is not part of a BlurHash; a transparent pixel must encode as its colour. */
    @Test
    fun `the alpha channel is ignored`() {
        val opaqueGrid = PixelGrid(GRID, GRID, IntArray(GRID * GRID) { 0xFF shl 24 or 0x336699 })
        val transparentGrid = PixelGrid(GRID, GRID, IntArray(GRID * GRID) { 0x336699 })
        assertEquals(BlurHash.encode(opaqueGrid), BlurHash.encode(transparentGrid))
    }

    // --- structure and bounds -------------------------------------------------

    @Test
    fun `length is the reference formula, and the shipped size fits the server bound`() {
        assertEquals(28, BlurHash.LENGTH)
        assertEquals(BlurHash.LENGTH, BlurHash.encode(solid(RED)).length)
        assertTrue(BlurHash.LENGTH in 6..64, "the shipped hash is ${BlurHash.LENGTH} characters")
        for (x in 1..9) {
            for (y in 1..9) {
                assertEquals(
                    1 + 1 + 4 + 2 * (x * y - 1),
                    BlurHash.encode(solid(RED), x, y).length,
                    "components ${x}x$y",
                )
            }
        }
    }

    /**
     * The server refuses anything outside base83, so a character this encoder can emit but
     * that regex cannot accept would be a 422 on every image sent.
     */
    @Test
    fun `every character is in the alphabet the server accepts`() {
        val allowed = Regex("^[0-9A-Za-z#\$%*+,\\-.:;=?@\\[\\]^_{|}~]{6,64}$")
        for (rgb in listOf(WHITE, BLACK, RED, 0x808080, 0x336699, 0x0F0F0F, 0xFEFEFE)) {
            val hash = BlurHash.encode(solid(rgb))
            assertTrue(allowed.matches(hash), "$hash is not acceptable base83")
        }
    }

    @Test
    fun `encoding is deterministic`() {
        val grid = gradient()
        val first = BlurHash.encode(grid)
        repeat(3) { assertEquals(first, BlurHash.encode(grid)) }
    }

    @Test
    fun `different images produce different hashes`() {
        assertNotEquals(BlurHash.encode(solid(WHITE)), BlurHash.encode(solid(BLACK)))
        assertNotEquals(BlurHash.encode(gradient()), BlurHash.encode(solid(0x808080)))
    }

    @Test
    fun `component counts outside 1 to 9 are refused`() {
        assertFailsWith<IllegalArgumentException> { BlurHash.encode(solid(RED), componentsX = 0, componentsY = 3) }
        assertFailsWith<IllegalArgumentException> { BlurHash.encode(solid(RED), componentsX = 10, componentsY = 3) }
        assertFailsWith<IllegalArgumentException> { BlurHash.encode(solid(RED), componentsX = 4, componentsY = 0) }
    }

    @Test
    fun `a malformed grid is refused rather than silently mis-encoded`() {
        assertFailsWith<IllegalArgumentException> { BlurHash.encode(PixelGrid(0, 0, IntArray(0))) }
        assertFailsWith<IllegalArgumentException> { BlurHash.encode(PixelGrid(4, 4, IntArray(9))) }
    }

    /** The staging pipeline calls this on a thumbnail that may have failed to decode. */
    @Test
    fun `encodeOrNull returns null for an unusable grid instead of throwing`() {
        assertNull(BlurHash.encodeOrNull(null))
        assertNull(BlurHash.encodeOrNull(PixelGrid(0, 0, IntArray(0))))
        assertNull(BlurHash.encodeOrNull(PixelGrid(4, 4, IntArray(9))))
        assertEquals(BlurHash.LENGTH, BlurHash.encodeOrNull(solid(RED))?.length)
    }

    /*
     * The decoder is pinned the same way the encoder is, and it has to be: a wrong inverse DCT
     * produces a blur that looks entirely plausible and is simply not this photograph's blur,
     * and the bubble it paints behind renders either way. What follows therefore asserts values
     * — an average colour, a left-versus-right ordering — rather than that a grid of the right
     * size came back.
     */

    /**
     * The vector that pins the decoder to the same reference the encoder is pinned to: decode
     * the published `pic2.png` hash, encode the reconstruction, and get the original's average
     * colour back.
     */
    @Test
    fun `decodes the published reference vector back to its own average colour`() {
        val decoded = requireNotNull(BlurHash.decode(PIC2, 128, 128))
        assertEquals(128 * 128, decoded.argb.size)
        assertNear(dcOf(PIC2), dcOf(BlurHash.encode(decoded)), tolerance = 2, "pic2 round trip")
    }

    /**
     * The round trip that ties the two halves together on values this file already asserts the
     * encoder against: a solid colour encodes to a hash whose decode averages back to that
     * colour. It fails if the sRGB curve or the DC normalisation is wrong in *either*
     * direction, which no single-direction test can see.
     */
    @Test
    fun `an encode and a decode round-trip to the original average colour`() {
        for (rgb in listOf(0x336699, 0x808080, 0xC02010, 0x101010)) {
            assertNear(rgb, meanOf(requireNotNull(BlurHash.decode(BlurHash.encode(solid(rgb)), 64, 64))), 8, "rgb $rgb")
        }
    }

    /**
     * The transposition fence, and the reason it is a separate test.
     *
     * This is the encoder's own black-and-white vertical split — black on the left half, white
     * on the right — so a decoder that swapped x for y in the basis loop would return a
     * *horizontal* split and every other assertion in this file would still pass. The average
     * colour is identical either way; only the ordering catches it.
     */
    @Test
    fun `a vertical split decodes dark on the left and light on the right, not top and bottom`() {
        val hash = "L~Lqe900Rj-;ofWBayj[fQfQfQfQ"
        val decoded = requireNotNull(BlurHash.decode(hash, 16, 16))
        val left = luminanceOf(decoded, 2, 8)
        val right = luminanceOf(decoded, 13, 8)
        val top = luminanceOf(decoded, 8, 2)
        val bottom = luminanceOf(decoded, 8, 13)
        assertTrue(right > left + 64, "left $left should be much darker than right $right")
        assertTrue(kotlin.math.abs(top - bottom) < 32, "top $top and bottom $bottom should be alike")
    }

    /**
     * The same fence again, exactly rather than by inequality, using the two encoder vectors
     * above that differ only by transposition: a 3×1 row of red/green/blue and the 1×3 column
     * built from the same three pixels.
     *
     * Their decodes must be each other's transpose, pixel for pixel, and nothing but a correct
     * `cos(PI * cx * x / width) * cos(PI * cy * y / height)` produces that. An x/y swap in the
     * basis loop makes the two decodes *identical* instead, which the inequality test above
     * cannot distinguish from correct on a symmetric image.
     */
    @Test
    fun `the decodes of a row and its column are exact transposes of each other`() {
        val row = requireNotNull(BlurHash.decode("K~H_=B}}_%~q}}_%~q}}_%", EDGE, EDGE))
        val column = requireNotNull(BlurHash.decode("K~H_=B~q~q}}}}}}_%_%_%", EDGE, EDGE))
        for (y in 0 until EDGE) {
            for (x in 0 until EDGE) {
                assertEquals(row.argb[y * EDGE + x], column.argb[x * EDGE + y], "pixel ($x,$y)")
            }
        }
        // …and they are not the same image, which is what makes the equality above content.
        assertNotEquals(row, column)
    }

    /** Every decoded pixel is opaque: alpha is not part of a BlurHash in either direction. */
    @Test
    fun `every decoded pixel is opaque and the grid is the size that was asked for`() {
        val decoded = requireNotNull(BlurHash.decode(PIC2, 7, 3))
        assertEquals(7, decoded.width)
        assertEquals(3, decoded.height)
        assertEquals(21, decoded.argb.size)
        assertTrue(decoded.argb.all { (it ushr 24) == 0xFF }, "a decoded pixel was not opaque")
    }

    @Test
    fun `decoding is deterministic`() {
        val first = requireNotNull(BlurHash.decode(PIC2, 16, 16))
        repeat(3) { assertEquals(first, BlurHash.decode(PIC2, 16, 16)) }
    }

    /** A malformed hash paints nothing rather than throwing or painting something. */
    @Test
    fun `a malformed hash decodes to null instead of throwing or guessing`() {
        assertNull(BlurHash.decode("", 8, 8), "empty")
        assertNull(BlurHash.decode("L9TSU", 8, 8), "shorter than the shortest well-formed hash")
        assertNull(BlurHash.decode(PIC2.dropLast(1), 8, 8), "truncated: length disagrees with the size flag")
        assertNull(BlurHash.decode(PIC2 + "fQ", 8, 8), "over-long: length disagrees with the size flag")
        assertNull(BlurHash.decode("L9TSUA~qfQ~q~qoffQoffQfQfQf/", 8, 8), "a character outside base83")
        assertNull(BlurHash.decode("L9TSUA~qfQ~q~qoffQoffQfQfQfQ", 0, 8), "zero width")
        assertNull(BlurHash.decode("L9TSUA~qfQ~q~qoffQoffQfQfQfQ", 8, -1), "negative height")
    }

    /**
     * A 1×1 hash — the shortest well-formed one — is a single flat colour, and decoding it at
     * any size gives that colour exactly, since there is no AC term to modulate it.
     */
    @Test
    fun `a one-component hash decodes to a flat colour`() {
        val hash = BlurHash.encode(solid(RED), componentsX = 1, componentsY = 1)
        val decoded = requireNotNull(BlurHash.decode(hash, 5, 4))
        assertEquals(setOf(opaque(RED)), decoded.argb.toSet())
    }

    // --- helpers ---------------------------------------------------------------

    /** The mean of a decoded grid, per channel, as an `0xRRGGBB` integer. */
    private fun meanOf(grid: PixelGrid): Int {
        var r = 0L
        var g = 0L
        var b = 0L
        grid.argb.forEach {
            r += (it shr 16) and 0xFF
            g += (it shr 8) and 0xFF
            b += it and 0xFF
        }
        val n = grid.argb.size
        return (((r / n).toInt()) shl 16) or (((g / n).toInt()) shl 8) or (b / n).toInt()
    }

    private fun luminanceOf(grid: PixelGrid, x: Int, y: Int): Int {
        val pixel = grid.argb[y * grid.width + x]
        return (((pixel shr 16) and 0xFF) + ((pixel shr 8) and 0xFF) + (pixel and 0xFF)) / 3
    }

    private fun assertNear(expected: Int, actual: Int, tolerance: Int, label: String) {
        for (shift in listOf(16, 8, 0)) {
            val e = (expected shr shift) and 0xFF
            val a = (actual shr shift) and 0xFF
            assertTrue(
                kotlin.math.abs(e - a) <= tolerance,
                "$label: channel at bit $shift was $a, expected $e ± $tolerance (whole value $actual vs $expected)",
            )
        }
    }

    private companion object {
        /** `pic2.png` at 4×3, from the reference project's `Algorithm.md`. */
        const val PIC2 = "LlMF%n00%#MwS|WCWEM{R*bbWBbH"

        /**
         * A decode grid small enough to compare pixel-for-pixel in a test and odd enough that
         * a transposition cannot hide behind a symmetry.
         */
        const val EDGE = 9

        const val GRID = 32
        const val WHITE = 0xFFFFFF
        const val BLACK = 0x000000
        const val RED = 0xFF0000
        const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#\$%*+,-.:;=?@[]^_{|}~"
    }

    private fun opaque(rgb: Int) = (0xFF shl 24) or rgb

    private fun solid(rgb: Int, edge: Int = GRID) = PixelGrid(edge, edge, IntArray(edge * edge) { opaque(rgb) })

    private fun gradient() = PixelGrid(
        GRID,
        GRID,
        IntArray(GRID * GRID) { i ->
            val x = (i % GRID) * 8
            val y = (i / GRID) * 8
            opaque((x shl 16) or (y shl 8) or 0x40)
        },
    )

    /** Decodes characters 2..5 of a hash back to an `0xRRGGBB` integer. */
    private fun dcOf(hash: String): Int = hash.substring(2, 6).fold(0) { acc, c -> acc * 83 + ALPHABET.indexOf(c) }
}
