package chat.skein.media

/**
 * What content arrived through, for the send-at-once and preview rules: a keyboard, the
 * field's own paste, or a drop. Mirrors
 * `androidx.compose.foundation.content.TransferableContent.Source`'s three values — declared
 * here, in `commonMain`, because that platform type is Android/desktop-only and the routing
 * decisions in this file must stay in `commonMain` with everything else `MediaPlatform` seams.
 */
enum class InsertSource { KEYBOARD, CLIPBOARD, DRAG }

/**
 * The container families [ImageSniff] tells apart, plus everything it does not recognise at
 * all.
 */
enum class SniffedFormat { GIF, WEBP, PNG, JPEG, HEIC, AVIF, BMP, MP4, OTHER }

/** What [ImageSniff.of] read from a file's first bytes. */
data class SniffResult(
    val format: SniffedFormat,
    val animated: Boolean,
    val alphaCapable: Boolean,
    val canvasWidth: Int? = null,
    val canvasHeight: Int? = null,
)

enum class InsertRoute {
    /**
     * GIF, or an animated WebP at or under 2048 px on its longest edge: keep the bytes, mark
     * animated, and copy with [copyCapped].
     */
    ANIMATED,

    MAYBE_TRANSPARENT,

    /** Every other image: the existing `stageImage` JPEG path, unchanged. */
    STILL,

    /** MP4: the existing `stageVideo` path, unchanged. */
    VIDEO,

    /** Nothing here was copied. The short "can't be sent" message, and nothing kept. */
    UNSUPPORTED,
}

const val ANIMATED_MAX_EDGE = 2048

fun SniffResult.route(): InsertRoute = when {
    format == SniffedFormat.MP4 -> InsertRoute.VIDEO
    animated && exceedsAnimatedBound() -> InsertRoute.STILL
    animated -> InsertRoute.ANIMATED
    alphaCapable -> InsertRoute.MAYBE_TRANSPARENT
    format == SniffedFormat.OTHER -> InsertRoute.UNSUPPORTED
    else -> InsertRoute.STILL
}

private fun SniffResult.exceedsAnimatedBound(): Boolean {
    val w = canvasWidth ?: return false
    val h = canvasHeight ?: return false
    return maxOf(w, h) > ANIMATED_MAX_EDGE
}

object ImageSniff {
    /**
     * WebP VP8X flags byte (file offset 20) — the same bits `AnimatedImage` clears
     * server-side, read here rather than cleared.
     */
    private const val VP8X_ANIM_BIT = 0x02
    private const val VP8X_ALPHA_BIT = 0x10

    private val HEIC_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1")
    private val AVIF_BRANDS = setOf("avif", "avis")

    fun of(head: ByteArray): SniffResult = when {
        isGif(head) -> gifResult(head)
        isRiffWebp(head) -> webpResult(head)
        isPng(head) -> pngResult(head)
        isJpeg(head) -> SniffResult(SniffedFormat.JPEG, animated = false, alphaCapable = false)
        isBmp(head) -> SniffResult(SniffedFormat.BMP, animated = false, alphaCapable = false)
        isIsoBmff(head) -> isoBmffResult(head)
        else -> SniffResult(SniffedFormat.OTHER, animated = false, alphaCapable = false)
    }

    private fun isGif(head: ByteArray): Boolean = head.size >= GIF_HEADER_LEN &&
        head.ascii(0, 3) == "GIF" &&
        head[3] == '8'.code.toByte() &&
        (head[4] == '7'.code.toByte() || head[4] == '9'.code.toByte()) &&
        head[5] == 'a'.code.toByte()

    private fun gifResult(head: ByteArray): SniffResult {
        if (head.size < GIF_SCREEN_END) return SniffResult(SniffedFormat.GIF, animated = true, alphaCapable = false)
        return SniffResult(
            SniffedFormat.GIF,
            animated = true,
            alphaCapable = false,
            canvasWidth = readU16LE(head, GIF_WIDTH_OFFSET),
            canvasHeight = readU16LE(head, GIF_HEIGHT_OFFSET),
        )
    }

    private fun isRiffWebp(head: ByteArray): Boolean =
        head.size >= WEBP_FOURCC_OFFSET && head.ascii(0, 4) == "RIFF" && head.ascii(WEBP_TAG_OFFSET, 4) == "WEBP"

    private fun webpResult(head: ByteArray): SniffResult {
        if (head.size < VP8X_FLAGS_OFFSET) return SniffResult(SniffedFormat.WEBP, animated = false, alphaCapable = false)
        return when (head.ascii(WEBP_FOURCC_OFFSET, 4)) {
            "VP8X" -> vp8xResult(head)

            "VP8L" -> SniffResult(SniffedFormat.WEBP, animated = false, alphaCapable = true)

            // Plain "VP8 " (lossy, non-extended): no alpha channel exists outside a VP8X
            // container, and no animation without one either.
            else -> SniffResult(SniffedFormat.WEBP, animated = false, alphaCapable = false)
        }
    }

    private fun vp8xResult(head: ByteArray): SniffResult {
        if (head.size < VP8X_CANVAS_END) return SniffResult(SniffedFormat.WEBP, animated = false, alphaCapable = false)
        val flags = head[VP8X_FLAGS_OFFSET].toInt() and BYTE_MASK
        return SniffResult(
            SniffedFormat.WEBP,
            animated = (flags and VP8X_ANIM_BIT) != 0,
            alphaCapable = (flags and VP8X_ALPHA_BIT) != 0,
            // "Canvas Width/Height Minus One", 24-bit LE each.
            canvasWidth = readU24LE(head, VP8X_WIDTH_OFFSET) + 1,
            canvasHeight = readU24LE(head, VP8X_HEIGHT_OFFSET) + 1,
        )
    }

    private fun isPng(head: ByteArray): Boolean =
        head.size >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { head[it] == PNG_SIGNATURE[it] }

    private fun pngResult(head: ByteArray): SniffResult {
        if (head.size < PNG_COLOUR_TYPE_OFFSET + 1) return SniffResult(SniffedFormat.PNG, animated = false, alphaCapable = false)
        val colourType = head[PNG_COLOUR_TYPE_OFFSET].toInt() and BYTE_MASK
        // IHDR colour type: 0 grey, 2 truecolour, 3 indexed (may carry a tRNS alpha table), 4
        // grey+alpha, 6 truecolour+alpha.
        val alphaCapable = colourType == PNG_COLOUR_INDEXED || colourType == PNG_COLOUR_GREY_ALPHA || colourType == PNG_COLOUR_RGBA
        return SniffResult(SniffedFormat.PNG, animated = false, alphaCapable = alphaCapable)
    }

    private fun isJpeg(head: ByteArray): Boolean =
        head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()

    private fun isBmp(head: ByteArray): Boolean = head.size >= 2 && head[0] == 'B'.code.toByte() && head[1] == 'M'.code.toByte()

    /**
     * ISO base media file format (MP4, HEIC and AVIF alike): a `ftyp` box at offset 4, its
     * major brand a 4-character code at offset 8 (ISO/IEC 14496-12).
     */
    private fun isIsoBmff(head: ByteArray): Boolean = head.size >= ISO_BRAND_OFFSET + 4 && head.ascii(ISO_FTYP_OFFSET, 4) == "ftyp"

    private fun isoBmffResult(head: ByteArray): SniffResult {
        val brand = head.ascii(ISO_BRAND_OFFSET, 4)
        val format = when (brand) {
            in HEIC_BRANDS -> SniffedFormat.HEIC
            in AVIF_BRANDS -> SniffedFormat.AVIF
            else -> SniffedFormat.MP4
        }
        return SniffResult(format, animated = false, alphaCapable = false)
    }

    private fun ByteArray.ascii(offset: Int, length: Int): String =
        String(CharArray(length) { (this[offset + it].toInt() and BYTE_MASK).toChar() })

    private fun readU16LE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and BYTE_MASK) or ((b[offset + 1].toInt() and BYTE_MASK) shl 8)

    private fun readU24LE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and BYTE_MASK) or ((b[offset + 1].toInt() and BYTE_MASK) shl 8) or ((b[offset + 2].toInt() and BYTE_MASK) shl 16)

    private const val BYTE_MASK = 0xFF
    private const val GIF_HEADER_LEN = 6
    private const val GIF_WIDTH_OFFSET = 6
    private const val GIF_HEIGHT_OFFSET = 8
    private const val GIF_SCREEN_END = 10
    private const val WEBP_TAG_OFFSET = 8
    private const val WEBP_FOURCC_OFFSET = 12
    private const val VP8X_FLAGS_OFFSET = 20
    private const val VP8X_WIDTH_OFFSET = 24
    private const val VP8X_HEIGHT_OFFSET = 27
    private const val VP8X_CANVAS_END = 30
    private const val PNG_COLOUR_TYPE_OFFSET = 25
    private const val PNG_COLOUR_INDEXED = 3
    private const val PNG_COLOUR_GREY_ALPHA = 4
    private const val PNG_COLOUR_RGBA = 6
    private const val ISO_FTYP_OFFSET = 4
    private const val ISO_BRAND_OFFSET = 8
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
}
