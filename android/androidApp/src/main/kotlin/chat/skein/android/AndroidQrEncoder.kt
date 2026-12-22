package chat.skein.android

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import chat.skein.platform.QrEncoder
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

class AndroidQrEncoder : QrEncoder {

    /**
     * `null` for a payload ZXing cannot encode — which at this size means one longer than a
     * version-40 code holds, i.e. never for a profile link, but a `WriterException` reaching
     * the Profile screen as a crash would be a poor trade for a picture. The caller treats "no
     * encoder" and "could not encode" identically (see [QrEncoder.encode]).
     */
    override fun encode(text: String, sizePx: Int): ImageBitmap? = runCatching {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, HINTS)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val row = y * sizePx
            for (x in 0 until sizePx) {
                pixels[row + x] = if (matrix[x, y]) DARK else LIGHT
            }
        }
        Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888).asImageBitmap()
    }.getOrNull()

    private companion object {
        /** Four modules of white on every side — the specification's minimum quiet zone. */
        const val MARGIN = 4

        /**
         * `M` — 15% recovery, ZXing's own default, and the right point on the curve for a code
         * shown on a screen rather than printed on a box that gets scuffed. A higher level
         * would mean a denser code for a payload that is already short.
         */
        val HINTS: Map<EncodeHintType, Any> = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to MARGIN,
            // The payload is a URL: ASCII throughout, so this only settles what ZXing would
            // otherwise guess from the platform default charset.
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )

        const val DARK = 0xFF000000.toInt()
        const val LIGHT = 0xFFFFFFFF.toInt()
    }
}
