package chat.skein.media

/**
 * Counts frames in an already-staged GIF or animated WebP by a structural byte walk — never
 * decoding a pixel, the server's own reason for walking rather than decoding: a GIF's every
 * frame decoded at once would hold them all in memory together, for no gain over reading the
 * container's own frame boundaries.
 */
fun gifFrameCount(bytes: ByteArray): Int {
    if (bytes.size < GIF_MIN_HEADER) return 0
    var pos = GIF_MIN_HEADER
    val packed = bytes[GIF_PACKED_OFFSET].toInt() and BYTE_MASK
    if (packed and GCT_FLAG != 0) pos += gifColorTableSize(packed)
    var frames = 0
    while (pos < bytes.size) {
        val marker = bytes[pos].toInt() and BYTE_MASK
        pos++
        when (marker) {
            GIF_TRAILER -> return frames

            GIF_EXTENSION_INTRODUCER -> {
                if (pos >= bytes.size) return frames
                pos++ // the extension's own label byte
                pos = skipGifSubBlocks(bytes, pos) ?: return frames
            }

            GIF_IMAGE_SEPARATOR -> {
                frames++
                if (pos + GIF_IMAGE_DESCRIPTOR_LEN > bytes.size) return frames
                val localPacked = bytes[pos + GIF_IMAGE_DESCRIPTOR_LEN - 1].toInt() and BYTE_MASK
                pos += GIF_IMAGE_DESCRIPTOR_LEN
                if (localPacked and GCT_FLAG != 0) pos += gifColorTableSize(localPacked)
                if (pos >= bytes.size) return frames
                pos++ // LZW minimum code size
                pos = skipGifSubBlocks(bytes, pos) ?: return frames
            }

            else -> return frames // an unrecognised block: stop rather than guess further
        }
    }
    return frames
}

private fun gifColorTableSize(packed: Int): Int = 3 * (1 shl ((packed and 0x07) + 1))

/**
 * A GIF sub-block series (length-prefixed, a zero-length one terminates), returning the
 * position just past the terminator, or null once the data runs out first.
 */
private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int? {
    var pos = start
    while (true) {
        if (pos >= bytes.size) return null
        val size = bytes[pos].toInt() and BYTE_MASK
        pos++
        if (size == 0) return pos
        pos += size
        if (pos > bytes.size) return null
    }
}

private const val GIF_MIN_HEADER = 13 // "GIF87a"/"GIF89a" (6) + logical screen descriptor (7)
private const val GIF_PACKED_OFFSET = 10
private const val GCT_FLAG = 0x80
private const val GIF_TRAILER = 0x3B
private const val GIF_EXTENSION_INTRODUCER = 0x21
private const val GIF_IMAGE_SEPARATOR = 0x2C
private const val GIF_IMAGE_DESCRIPTOR_LEN = 9 // left, top, width, height (2 each) + packed (1)

/**
 * The WebP sibling of [gifFrameCount]: every `ANMF` chunk inside the RIFF/WEBP container is
 * one frame (a VP8X-extended, `ANIM`-carrying WebP — the only WebP shape [ImageSniff] ever
 * marks animated in the first place). Every OTHER top-level chunk (`VP8X`, `ANIM`, `ICCP`,
 * `EXIF`, `XMP `…) is skipped by its own declared size, exactly `App\Support\AnimatedImage`'s
 * server-side walk.
 */
fun webpFrameCount(bytes: ByteArray): Int {
    if (bytes.size < WEBP_CHUNKS_OFFSET) return 0
    if (!bytes.asciiEquals(0, "RIFF") || !bytes.asciiEquals(WEBP_FOURCC_OFFSET, "WEBP")) return 0
    var pos = WEBP_CHUNKS_OFFSET
    var frames = 0
    while (pos + WEBP_CHUNK_HEADER_LEN <= bytes.size) {
        val fourCc = bytes.ascii(pos, 4)
        val size = readU32LE(bytes, pos + 4)
        pos += WEBP_CHUNK_HEADER_LEN
        if (fourCc == "ANMF") frames++
        if (size < 0 || size > bytes.size - pos) return frames // truncated or a garbage size
        pos += size.toInt()
        if (size % 2 == 1L) {
            if (pos >= bytes.size) return frames
            pos++ // RIFF's own even-alignment padding byte
        }
    }
    return frames
}

private fun ByteArray.ascii(offset: Int, length: Int): String =
    String(CharArray(length) { (this[offset + it].toInt() and BYTE_MASK).toChar() })

private fun ByteArray.asciiEquals(offset: Int, value: String): Boolean =
    size >= offset + value.length && ascii(offset, value.length) == value

private fun readU32LE(b: ByteArray, offset: Int): Long = (b[offset].toLong() and 0xFF) or ((b[offset + 1].toLong() and 0xFF) shl 8) or
    ((b[offset + 2].toLong() and 0xFF) shl 16) or ((b[offset + 3].toLong() and 0xFF) shl 24)

private const val BYTE_MASK = 0xFF
private const val WEBP_FOURCC_OFFSET = 8
private const val WEBP_CHUNKS_OFFSET = 12
private const val WEBP_CHUNK_HEADER_LEN = 8 // 4-byte FourCC + 4-byte LE size
