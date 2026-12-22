package chat.skein.media

import chat.skein.platform.PixelGrid

data class TransparencyScan(val transparent: Boolean, val stickerShaped: Boolean)

fun PixelGrid.scanTransparency(): TransparencyScan {
    if (width <= 0 || height <= 0 || argb.isEmpty()) return TransparencyScan(transparent = false, stickerShaped = false)
    var transparent = false
    for (pixel in argb) {
        if (alphaOf(pixel) < OPAQUE) {
            transparent = true
            break
        }
    }
    val corners = intArrayOf(argb[0], argb[width - 1], argb[(height - 1) * width], argb[argb.size - 1])
    val stickerShaped = corners.all { alphaOf(it) == 0 }
    return TransparencyScan(transparent, stickerShaped)
}

fun borderlessFor(scan: TransparencyScan, width: Int, height: Int): Boolean =
    scan.stickerShaped && width > 0 && height > 0 && maxOf(width, height) <= MediaCaps.BORDERLESS_MAX_EDGE

private fun alphaOf(argbPixel: Int): Int = (argbPixel ushr 24) and 0xFF

private const val OPAQUE = 255

fun PixelGrid.compositedOverMidGrey(): PixelGrid {
    if (argb.isEmpty()) return this
    val out = IntArray(argb.size)
    for (i in argb.indices) {
        val pixel = argb[i]
        val alpha = alphaOf(pixel)
        if (alpha == OPAQUE) {
            out[i] = pixel
            continue
        }
        val inverse = OPAQUE - alpha
        val r = (((pixel ushr 16) and 0xFF) * alpha + MID_GREY * inverse) / OPAQUE
        val g = (((pixel ushr 8) and 0xFF) * alpha + MID_GREY * inverse) / OPAQUE
        val b = ((pixel and 0xFF) * alpha + MID_GREY * inverse) / OPAQUE
        out[i] = (OPAQUE shl 24) or (r shl 16) or (g shl 8) or b
    }
    return PixelGrid(width, height, out)
}

private const val MID_GREY = 128
