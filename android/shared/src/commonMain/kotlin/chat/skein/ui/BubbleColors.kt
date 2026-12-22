package chat.skein.ui

import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.pow

/**
 * A sender's name, or a quote's accent, drawn on a bubble fill.
 *
 * The spool colour stays on the avatar, so a person and their name still match by hue; only the
 * TEXT is stepped: darker on a light fill, lighter on a dark one, in HSL lightness steps with
 * hue and saturation kept, until it reaches [NAME_CONTRAST] against [fill].
 */
internal fun bubbleNameColor(spool: Color, fill: Color): Color {
    if (wcagContrast(spool, fill) >= NAME_CONTRAST) return spool
    val darken = wcagLuminance(fill) > wcagLuminance(spool)
    val (h, s, l) = spool.toHsl()
    var lightness = l
    var candidate = spool
    repeat(MAX_STEPS) {
        lightness = (if (darken) lightness - STEP else lightness + STEP).coerceIn(0f, 1f)
        candidate = hslColor(h, s, lightness, spool.alpha)
        if (wcagContrast(candidate, fill) >= NAME_CONTRAST) return candidate
    }
    return candidate
}

/**
 * WCAG 2.1 contrast ratio over relative luminance: `(lighter + 0.05) / (darker + 0.05)`.
 */
internal fun wcagContrast(a: Color, b: Color): Double {
    val la = wcagLuminance(a)
    val lb = wcagLuminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

internal fun wcagLuminance(c: Color): Double {
    fun lin(v: Float): Double = v.toDouble().let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    return 0.2126 * lin(c.red) + 0.7152 * lin(c.green) + 0.0722 * lin(c.blue)
}

private fun Color.toHsl(): Triple<Float, Float, Float> {
    val max = maxOf(red, green, blue)
    val min = minOf(red, green, blue)
    val l = (max + min) / 2f
    val d = max - min
    if (d == 0f) return Triple(0f, 0f, l)
    val s = d / (1f - abs(2f * l - 1f))
    val h = when (max) {
        red -> ((green - blue) / d).mod(6f)
        green -> (blue - red) / d + 2f
        else -> (red - green) / d + 4f
    } * 60f
    return Triple(h, s, l)
}

private fun hslColor(h: Float, s: Float, l: Float, alpha: Float): Color {
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h / 60f).mod(2f) - 1f))
    val m = l - c / 2f
    val (r, g, b) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color((r + m).coerceIn(0f, 1f), (g + m).coerceIn(0f, 1f), (b + m).coerceIn(0f, 1f), alpha)
}

/** Text contrast, WCAG 1.4.3 AA for body-size text. */
private const val NAME_CONTRAST = 4.5
private const val STEP = 0.02f
private const val MAX_STEPS = 50
