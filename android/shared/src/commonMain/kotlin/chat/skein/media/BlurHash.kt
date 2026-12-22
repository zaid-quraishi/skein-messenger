package chat.skein.media

import chat.skein.platform.PixelGrid
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.withSign

/** The BlurHash encoder and decoder — a DCT over a small pixel grid, and its inverse. */
object BlurHash {

    const val COMPONENTS_X = 4
    const val COMPONENTS_Y = 3

    /** `1 + 1 + 4 + 2 * (x * y - 1)` — 28 characters at 4×3, inside the server's 64 bound. */
    const val LENGTH: Int = 1 + 1 + 4 + 2 * (COMPONENTS_X * COMPONENTS_Y - 1)

    private const val ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#\$%*+,-.:;=?@[]^_{|}~"
    private const val BASE = 83
    private const val MAX_COMPONENTS = 9
    private const val AC_QUANT_MAX = 82
    private const val AC_SCALE = 166f
    private const val AC_LEVELS = 19
    private const val AC_HALF = 9

    /** `4 + 2 * 1 * 1` — a 1×1 hash, the shortest well-formed one. */
    private const val MIN_LENGTH = 6

    /**
     * Encodes [grid] as a BlurHash string of exactly [LENGTH] characters.
     *
     * @throws IllegalArgumentException if the grid is empty or its array does not match its
     *   declared dimensions — a silently-wrong hash is worse than a loud one, and the only
     *   caller is the staging pipeline, which has just produced the grid itself.
     */
    fun encode(grid: PixelGrid, componentsX: Int = COMPONENTS_X, componentsY: Int = COMPONENTS_Y): String {
        require(componentsX in 1..MAX_COMPONENTS && componentsY in 1..MAX_COMPONENTS) {
            "BlurHash components must be 1..$MAX_COMPONENTS, got ${componentsX}x$componentsY"
        }
        require(grid.width > 0 && grid.height > 0) { "BlurHash needs a non-empty grid" }
        require(grid.argb.size == grid.width * grid.height) {
            "grid is ${grid.width}x${grid.height} but carries ${grid.argb.size} pixels"
        }

        // Linearise once. sRGBToLinear is a `pow` per channel per pixel and the basis loop
        // would otherwise repeat it for every one of the twelve components — twelve times the
        // transcendental work for a value that cannot have changed.
        val count = grid.argb.size
        val linear = FloatArray(count * 3)
        for (i in 0 until count) {
            val argb = grid.argb[i]
            linear[i * 3] = srgbToLinear((argb shr 16) and 0xFF)
            linear[i * 3 + 1] = srgbToLinear((argb shr 8) and 0xFF)
            linear[i * 3 + 2] = srgbToLinear(argb and 0xFF)
        }

        val factors = FloatArray(componentsX * componentsY * 3)
        for (y in 0 until componentsY) {
            for (x in 0 until componentsX) {
                basis(linear, grid.width, grid.height, x, y, factors, (y * componentsX + x) * 3)
            }
        }

        val acCount = componentsX * componentsY - 1
        val out = StringBuilder(1 + 1 + 4 + 2 * acCount)
        out.append(base83(componentsX - 1 + (componentsY - 1) * MAX_COMPONENTS, 1))

        val maximum: Float
        if (acCount > 0) {
            // Absolute values, AC terms only: index 3 onwards skips the DC triple.
            var actual = 0f
            for (i in 3 until factors.size) actual = maxOf(actual, abs(factors[i]))
            val quantised = floor(actual * AC_SCALE - 0.5f).toInt().coerceIn(0, AC_QUANT_MAX)
            maximum = (quantised + 1) / AC_SCALE
            out.append(base83(quantised, 1))
        } else {
            maximum = 1f
            out.append(base83(0, 1))
        }

        out.append(base83(encodeDc(factors[0], factors[1], factors[2]), 4))
        for (i in 1..acCount) {
            out.append(base83(encodeAc(factors[i * 3], factors[i * 3 + 1], factors[i * 3 + 2], maximum), 2))
        }
        return out.toString()
    }

    /** Convenience: `null` rather than a throw when there is nothing to encode. */
    fun encodeOrNull(grid: PixelGrid?): String? =
        grid?.takeIf { it.width > 0 && it.height > 0 && it.argb.size == it.width * it.height }?.let { encode(it) }

    /**
     * The inverse: a [PixelGrid] of [width] × [height] opaque ARGB pixels, or `null` when
     * [hash] is not a well-formed BlurHash.
     *
     * `null` rather than a throw, unlike [encode], and the asymmetry is deliberate: the
     * encoder's input is a grid this device just produced, so a malformed one is a defect worth
     * a loud failure, while the decoder's input arrived over the wire from a server whose
     * `blurhash` column another client wrote.
     */
    @Suppress("ReturnCount")
    fun decode(hash: String, width: Int, height: Int): PixelGrid? {
        if (width <= 0 || height <= 0 || hash.length < MIN_LENGTH) return null
        val sizeFlag = base83Value(hash, 0, 1)
        if (sizeFlag < 0) return null
        val componentsX = sizeFlag % MAX_COMPONENTS + 1
        val componentsY = sizeFlag / MAX_COMPONENTS + 1
        // The length is a FUNCTION of the size flag, so this rejects a truncated hash and a
        // hash whose flag disagrees with its payload in one comparison.
        if (hash.length != 4 + 2 * componentsX * componentsY) return null

        val quantised = base83Value(hash, 1, 2)
        val dc = base83Value(hash, 2, 6)
        if (quantised < 0 || dc < 0) return null
        // The reference takes a `punch` multiplier here that exaggerates the AC terms. It is
        // not carried: every caller wants the blur the encoder recorded, and a contrast knob
        // nobody turns is a parameter to keep faithful to a reference for no reader's benefit.
        val maximum = (quantised + 1) / AC_SCALE

        // Same layout as `encode`'s `factors`: one RGB triple per component, DC first.
        val colours = FloatArray(componentsX * componentsY * 3)
        colours[0] = srgbToLinear((dc shr 16) and 0xFF)
        colours[1] = srgbToLinear((dc shr 8) and 0xFF)
        colours[2] = srgbToLinear(dc and 0xFF)
        for (i in 1 until componentsX * componentsY) {
            val ac = base83Value(hash, 4 + i * 2, 6 + i * 2)
            if (ac < 0) return null
            colours[i * 3] = dequantiseAc(ac / (AC_LEVELS * AC_LEVELS), maximum)
            colours[i * 3 + 1] = dequantiseAc(ac / AC_LEVELS % AC_LEVELS, maximum)
            colours[i * 3 + 2] = dequantiseAc(ac % AC_LEVELS, maximum)
        }

        val argb = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (cy in 0 until componentsY) {
                    val cosY = cos(PI * cy * y / height).toFloat()
                    for (cx in 0 until componentsX) {
                        val weight = cos(PI * cx * x / width).toFloat() * cosY
                        val at = (cy * componentsX + cx) * 3
                        r += colours[at] * weight
                        g += colours[at + 1] * weight
                        b += colours[at + 2] * weight
                    }
                }
                argb[y * width + x] =
                    (0xFF shl 24) or (linearToSrgb(r) shl 16) or (linearToSrgb(g) shl 8) or linearToSrgb(b)
            }
        }
        return PixelGrid(width, height, argb)
    }

    private fun basis(linear: FloatArray, width: Int, height: Int, cx: Int, cy: Int, into: FloatArray, at: Int) {
        var r = 0f
        var g = 0f
        var b = 0f
        for (y in 0 until height) {
            val cosY = cos(PI * cy * y / height).toFloat()
            for (x in 0 until width) {
                val weight = cos(PI * cx * x / width).toFloat() * cosY
                val p = (y * width + x) * 3
                r += weight * linear[p]
                g += weight * linear[p + 1]
                b += weight * linear[p + 2]
            }
        }
        val normalisation = if (cx == 0 && cy == 0) 1f else 2f
        val scale = normalisation / (width * height)
        into[at] = r * scale
        into[at + 1] = g * scale
        into[at + 2] = b * scale
    }

    private fun encodeDc(r: Float, g: Float, b: Float): Int = (linearToSrgb(r) shl 16) + (linearToSrgb(g) shl 8) + linearToSrgb(b)

    private fun encodeAc(r: Float, g: Float, b: Float, maximum: Float): Int =
        quantiseAc(r, maximum) * AC_LEVELS * AC_LEVELS + quantiseAc(g, maximum) * AC_LEVELS + quantiseAc(b, maximum)

    private fun quantiseAc(value: Float, maximum: Float): Int =
        floor(signPow(value / maximum) * AC_HALF + AC_HALF + 0.5f).toInt().coerceIn(0, AC_LEVELS - 1)

    /** `copysign(sqrt(|v|), v)` — the reference's `signPow(v, 0.5)`. */
    private fun signPow(value: Float): Float = abs(value).pow(0.5f).withSign(value)

    /**
     * The decoder's half of the pair: `signPow(v, 2.0)`, written as `v * v` with the sign put
     * back. `pow(abs(v), 2f)` is the same number and a transcendental call per component per
     * pixel; this is the same arithmetic the reference's compiler emits for it.
     */
    private fun dequantiseAc(quantised: Int, maximum: Float): Float {
        val value = (quantised - AC_HALF) / AC_HALF.toFloat()
        return (value * value).withSign(value) * maximum
    }

    private fun srgbToLinear(value: Int): Float {
        val v = value / 255f
        return if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    /** Truncating `x + 0.5`, matching the reference's implicit `float`→`int` narrowing. */
    private fun linearToSrgb(value: Float): Int {
        val v = value.coerceIn(0f, 1f)
        val scaled = if (v <= 0.0031308f) v * 12.92f * 255f + 0.5f else (v.pow(1f / 2.4f) * 1.055f - 0.055f) * 255f + 0.5f
        return scaled.toInt().coerceIn(0, 255)
    }

    /**
     * [hash] `[from, to)` as a base83 integer, or `-1` for any character outside the alphabet
     * — which is what makes [decode] reject rather than mis-paint.
     */
    private fun base83Value(hash: String, from: Int, to: Int): Int {
        var out = 0
        for (i in from until to) {
            val digit = ALPHABET.indexOf(hash[i])
            if (digit < 0) return -1
            out = out * BASE + digit
        }
        return out
    }

    private fun base83(value: Int, length: Int): String {
        val out = CharArray(length)
        var divisor = 1
        repeat(length - 1) { divisor *= BASE }
        for (i in 0 until length) {
            out[i] = ALPHABET[(value / divisor) % BASE]
            divisor /= BASE
        }
        return out.concatToString()
    }
}
