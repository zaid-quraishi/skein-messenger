package chat.skein.ui

import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The contrast floor under every wallpaper option.
 *
 * `primaryContainer` resolves to `SkeinPalette.Indigo` `#26355C` in both `SkeinLightColors` and
 * `SkeinDarkColors` — the sent bubble is the same dark navy on a linen ground and on a loom
 * one. So a light-mode option must clear that navy as surely as a dark-mode one does, and the
 * palette's two-scheme shape offers no protection at all on the fill that matters most.
 */
class WallpaperContrastTest {

    @Test
    fun `every stop and every midpoint clears 3 to 1 against both fills in its own scheme`() {
        val failures = mutableListOf<String>()

        SkeinWallpapers.ALL.forEach { option ->
            listOf(
                Scheme("light", option.light, SkeinBubbleColors.Light.mineFill, SkeinBubbleColors.Light.theirsFill),
                Scheme("dark", option.dark, SkeinBubbleColors.Dark.mineFill, SkeinBubbleColors.Dark.theirsFill),
            ).forEach { scheme ->
                scheme.sampled().forEachIndexed { index, sample ->
                    val sent = contrastRatio(sample, scheme.sentFill)
                    val received = contrastRatio(sample, scheme.receivedFill)
                    if (sent < FLOOR || received < FLOOR) {
                        failures += "${option.id}/${scheme.name} sample $index ${sample.hex()}: " +
                            "vs sent ${"%.2f".format(sent)}, vs received ${"%.2f".format(received)}"
                    }
                }
            }
        }

        assertTrue(
            failures.isEmpty(),
            "these wallpaper samples fall below the 3:1 floor and must be REMOVED from the set " +
                "rather than tuned to the edge:\n" + failures.joinToString("\n"),
        )
    }

    @Test
    fun `the shipped set clears the floor with margin rather than sitting on it`() {
        val worst = SkeinWallpapers.ALL.minOf { option ->
            listOf(
                Scheme("light", option.light, SkeinBubbleColors.Light.mineFill, SkeinBubbleColors.Light.theirsFill),
                Scheme("dark", option.dark, SkeinBubbleColors.Dark.mineFill, SkeinBubbleColors.Dark.theirsFill),
            ).minOf { scheme ->
                scheme.sampled().minOf { minOf(contrastRatio(it, scheme.sentFill), contrastRatio(it, scheme.receivedFill)) }
            }
        }

        assertTrue(worst >= MARGIN, "worst ratio in the set is ${"%.3f".format(worst)}, below the $MARGIN working margin")
    }

    // `the sent fill is the same navy in both schemes` is retired.

    @Test
    fun `every option is identified once and defines both schemes`() {
        val ids = SkeinWallpapers.ALL.map { it.id }
        assertEquals(ids.distinct(), ids, "wallpaper ids are stored values and must be unique")
        SkeinWallpapers.ALL.forEach {
            assertTrue(it.light.isNotEmpty(), "${it.id} defines no light appearance")
            assertTrue(it.dark.isNotEmpty(), "${it.id} defines no dark appearance")
        }
        // A `StringResource`: "has no chooser label" is a type-level impossibility now rather
        // than a runtime check, so the property worth asserting is that no two options were
        // given the same one, which a copy-pasted `SkeinWallpaper(...)` line could still do
        // silently.
        val labels = SkeinWallpapers.ALL.map { it.label }
        assertEquals(labels.distinct(), labels, "two wallpaper options must not share one chooser label")
    }

    private class Scheme(val name: String, val stops: List<Color>, val sentFill: Color, val receivedFill: Color) {
        fun sampled(): List<Color> = stops + stops.zipWithNext { a, b -> midpoint(a, b) }
    }

    private companion object {
        const val FLOOR = 3.0
        const val MARGIN = 3.2
    }
}

/**
 * WCAG 2.1 contrast ratio, `(lighter + 0.05) / (darker + 0.05)` over relative luminance.
 *
 * Fifteen lines and no dependency — the alternative is a colour library on the test classpath
 * to do arithmetic that is written out in the specification itself. Lives here rather than in
 * `commonMain` because nothing the application *runs* needs it: the option set is a constant,
 * so the check belongs where constants are checked.
 */
internal fun contrastRatio(a: Color, b: Color): Double {
    val la = relativeLuminance(a)
    val lb = relativeLuminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

internal fun relativeLuminance(color: Color): Double =
    0.2126 * linearise(color.red) + 0.7152 * linearise(color.green) + 0.0722 * linearise(color.blue)

private fun linearise(channel: Float): Double {
    val c = channel.toDouble()
    return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
}

/**
 * Component-space midpoint, which is where the platform's linear-gradient shader puts it for
 * sRGB colours — not an Oklab or linear-light blend, which would be a different pixel.
 */
internal fun midpoint(a: Color, b: Color): Color =
    Color(red = (a.red + b.red) / 2f, green = (a.green + b.green) / 2f, blue = (a.blue + b.blue) / 2f)

private fun Color.hex(): String {
    fun channel(v: Float) = ((v * 255f).toInt().coerceIn(0, 255)).toString(16).padStart(2, '0').uppercase()
    return "#${channel(red)}${channel(green)}${channel(blue)}"
}
