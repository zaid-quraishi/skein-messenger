package chat.skein.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BubbleContrastTest {

    @Test
    fun `every D2 gate holds in both schemes`() {
        val failures = gates("light", palette(SkeinBubbleColors.Light, SkeinLightColors.background)) +
            gates("dark", palette(SkeinBubbleColors.Dark, SkeinDarkColors.background))
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `every spool name reaches 4_5 on theirsFill`() {
        val failures = mutableListOf<String>()
        for ((scheme, colors) in listOf("light" to SkeinBubbleColors.Light, "dark" to SkeinBubbleColors.Dark)) {
            SkeinPalette.Spools.forEach { spool ->
                val name = bubbleNameColor(spool, colors.theirsFill)
                val ratio = contrastRatio(name, colors.theirsFill)
                if (ratio < TEXT) failures += "$scheme spool ${spool.hexOf()} → ${name.hexOf()}: ${"%.2f".format(ratio)} < $TEXT"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a spool name keeps its hue`() {
        SkeinPalette.Spools.forEach { spool ->
            val name = bubbleNameColor(spool, SkeinBubbleColors.Dark.theirsFill)
            val drift = kotlin.math.abs(hueOf(name) - hueOf(spool))
            assertTrue(minOf(drift, 360f - drift) < 2f, "${spool.hexOf()} drifted ${"%.1f".format(drift)}° to ${name.hexOf()}")
        }
    }

    @Test
    fun `my own quote's accent reaches 4_5 on every block it sits on`() {
        val mine = BubbleQuote(
            messageId = "srv-1",
            senderId = "me",
            senderName = null,
            body = "mine",
            type = "text",
            deleted = false,
            attachmentKind = null,
            mine = true,
        )
        val failures = mutableListOf<String>()
        for ((scheme, colors, material) in SCHEMES) {
            val blocks = listOf(
                "a received bubble's quote" to colors.onTheirs.copy(alpha = colors.quoteTintAlpha).compositeOver(colors.theirsFill),
                "the composer's quote" to material.surfaceVariant.compositeOver(material.surface),
            )
            for ((where, fill) in blocks) {
                val ratio = contrastRatio(quoteAccent(mine, colors, onMineFill = false, blockFill = fill), fill)
                if (ratio < TEXT) failures += "$scheme $where ${"%.2f".format(ratio)} < $TEXT"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a contact or location card's name and secondary line reach 4_5 on both fills, in both schemes`() {
        val failures = mutableListOf<String>()
        for ((scheme, colors, _) in SCHEMES) {
            for ((side, mine) in listOf("mine" to true, "theirs" to false)) {
                val content = if (mine) colors.onMine else colors.onTheirs
                val card = cardColors(content, colors, mine)
                val fill = card.fill.compositeOver(if (mine) colors.mineFill else colors.theirsFill)
                val name = contrastRatio(content, fill)
                val secondary = contrastRatio(card.secondary.compositeOver(fill), fill)
                if (name < TEXT) failures += "$scheme $side name ${"%.2f".format(name)} < $TEXT"
                if (secondary < TEXT) failures += "$scheme $side secondary ${"%.2f".format(secondary)} < $TEXT"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `a failed tick on my own fill reaches 4_5`() {
        val failures = mutableListOf<String>()
        for ((scheme, colors, material) in SCHEMES) {
            val ratio = contrastRatio(tickVisual(MetaTick.Failed, colors, onFill = true, error = material.error).color, colors.mineFill)
            if (ratio < TEXT) failures += "$scheme failed tick on mineFill ${"%.2f".format(ratio)} < $TEXT"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun `the photo scrim's meta holds over a white picture`() {
        val scrim = Color.Black.copy(alpha = META_SCRIM_ALPHA).compositeOver(Color.White)
        val tick = contrastRatio(SkeinBubbleColors.Light.tickRead, scrim)
        val time = contrastRatio(Color.White, scrim)
        assertTrue(tick >= GRAPHIC, "the read tick on the scrim ${"%.2f".format(tick)} < $GRAPHIC")
        assertTrue(time >= TEXT, "the time on the scrim ${"%.2f".format(time)} < $TEXT")
        assertEquals(SkeinBubbleColors.Light.tickRead, SkeinBubbleColors.Dark.tickRead, "one tickRead, so one gate covers both schemes")
    }

    @Test
    fun `the chip text reads on every wallpaper in both schemes`() {
        val failures = mutableListOf<String>()
        for ((scheme, colors, _) in SCHEMES) {
            for (option in SkeinWallpapers.ALL) {
                for (stop in option.stopsFor(scheme == "dark")) {
                    val ratio = contrastRatio(colors.onChip, colors.chipFill.compositeOver(stop))
                    if (ratio < TEXT) failures += "$scheme ${option.id} ${stop.hexOf()}: ${"%.2f".format(ratio)} < $TEXT"
                }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("; "))
    }

    /** One scheme's colours, flattened so the gates read the same for any source. */
    private data class Palette(
        val background: Color,
        val mineFill: Color,
        val onMine: Color,
        val mineMeta: Color,
        val theirsFill: Color,
        val onTheirs: Color,
        val theirsMeta: Color,
        val tickRead: Color,
        val linkOnMine: Color,
        val linkOnTheirs: Color,
        val chipFill: Color,
        val onChip: Color,
        val failedOnMine: Color,
    )

    private fun palette(c: SkeinBubbleColors, background: Color) = Palette(
        background = background,
        mineFill = c.mineFill,
        onMine = c.onMine,
        mineMeta = c.mineMeta,
        theirsFill = c.theirsFill,
        onTheirs = c.onTheirs,
        theirsMeta = c.theirsMeta,
        tickRead = c.tickRead,
        linkOnMine = c.linkOnMine,
        linkOnTheirs = c.linkOnTheirs,
        chipFill = c.chipFill,
        onChip = c.onChip,
        failedOnMine = c.failedOnMine,
    )

    private fun gates(scheme: String, p: Palette): List<String> {
        val out = mutableListOf<String>()
        fun need(what: String, a: Color, b: Color, min: Double) {
            val ratio = contrastRatio(a, b)
            if (ratio < min) out += "$scheme $what ${"%.2f".format(ratio)} < $min"
        }
        need("onMine on mineFill", p.onMine, p.mineFill, TEXT)
        need("onTheirs on theirsFill", p.onTheirs, p.theirsFill, TEXT)
        need("mineMeta on mineFill", p.mineMeta, p.mineFill, TEXT)
        need("theirsMeta on theirsFill", p.theirsMeta, p.theirsFill, TEXT)
        need("tickRead on mineFill", p.tickRead, p.mineFill, GRAPHIC)
        need("linkOnMine on mineFill", p.linkOnMine, p.mineFill, TEXT)
        need("linkOnTheirs on theirsFill", p.linkOnTheirs, p.theirsFill, TEXT)
        need("onChip on chipFill", p.onChip, p.chipFill.compositeOver(p.background), TEXT)
        need("failedOnMine on mineFill", p.failedOnMine, p.mineFill, TEXT)
        need("failed glyph on mineFill", p.failedOnMine, p.mineFill, GRAPHIC)
        if (saturationOf(p.tickRead) < 0.5f) out += "$scheme tickRead saturation ${saturationOf(p.tickRead)} < 0.5"
        if (saturationOf(p.mineMeta) > 0.25f) out += "$scheme mineMeta saturation ${saturationOf(p.mineMeta)} > 0.25"
        if (scheme == "dark") {
            need("sent vs received", p.mineFill, p.theirsFill, SIDES)
            need("received vs background", p.theirsFill, p.background, 1.2)
        }
        return out
    }

    private fun saturationOf(c: Color): Float {
        val max = maxOf(c.red, c.green, c.blue)
        val min = minOf(c.red, c.green, c.blue)
        return if (max == 0f) 0f else (max - min) / max
    }

    private fun hueOf(c: Color): Float {
        val max = maxOf(c.red, c.green, c.blue)
        val min = minOf(c.red, c.green, c.blue)
        val d = max - min
        if (d == 0f) return 0f
        val h = when (max) {
            c.red -> ((c.green - c.blue) / d).mod(6f)
            c.green -> (c.blue - c.red) / d + 2f
            else -> (c.red - c.green) / d + 4f
        }
        return h * 60f
    }

    private fun Color.hexOf(): String {
        fun ch(v: Float) = ((v * 255f).toInt().coerceIn(0, 255)).toString(16).padStart(2, '0').uppercase()
        return "#${ch(red)}${ch(green)}${ch(blue)}"
    }

    private companion object {
        const val TEXT = 4.5
        const val GRAPHIC = 3.0
        const val SIDES = 1.5

        /** Each scheme's bubble colours with the Material scheme drawn around them. */
        val SCHEMES = listOf(
            Triple("light", SkeinBubbleColors.Light, SkeinLightColors),
            Triple("dark", SkeinBubbleColors.Dark, SkeinDarkColors),
        )
    }
}
