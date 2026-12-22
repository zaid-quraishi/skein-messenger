package chat.skein.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.resources.Res
import chat.skein.resources.wallpaper_dusk
import chat.skein.resources.wallpaper_ember
import chat.skein.resources.wallpaper_indigo
import chat.skein.resources.wallpaper_linen
import chat.skein.resources.wallpaper_loom
import chat.skein.resources.wallpaper_madder
import chat.skein.resources.wallpaper_mulberry
import chat.skein.resources.wallpaper_ochre
import chat.skein.resources.wallpaper_sage
import chat.skein.resources.wallpaper_teal
import chat.skein.resources.wallpaper_tide
import org.jetbrains.compose.resources.StringResource
import kotlin.math.PI
import kotlin.math.sin

/**
 * Skein's visual identity. A skein is wound thread, and every choice here comes from the
 * dye-house rather than the Material stock palette: indigo (the textile dye) as primary,
 * madder red as the warm accent, undyed linen as the light ground, the loom's dark wood as the
 * dark one. One typeface (Manrope) whose weights carry the whole hierarchy.
 *
 * The one deliberate signature is [SyncThread]: connectivity drawn as a literal thread under
 * the app bar — flat when live, weaving while it syncs, frayed to dashes when offline.
 * Everything else stays quiet on purpose.
 */
object SkeinPalette {
    // Dyes
    val Indigo = Color(0xFF26355C)
    val IndigoDeep = Color(0xFF1A2542)
    val IndigoBright = Color(0xFF4C63A8)
    val Madder = Color(0xFFC65B3F)

    // Grounds
    val Linen = Color(0xFFFAF7F2)
    val LinenRaised = Color(0xFFFFFFFF)
    val LinenLine = Color(0xFFE8E2D8)
    val InkOnLinen = Color(0xFF23262E)
    val FadedOnLinen = Color(0xFF77716A)

    val Loom = Color(0xFF14161D)
    val LoomRaised = Color(0xFF1C1F28)
    val LoomLine = Color(0xFF2A2E3A)
    val ThreadOnLoom = Color(0xFFE9E6E0)
    val FadedOnLoom = Color(0xFF8B8E99)

    /**
     * The spool rack: avatar colors hashed from a name. Adjacent hues are kept apart so two
     * spools in one list rarely read as the same yarn.
     */
    val Spools = listOf(
        Color(0xFF5B7DB1), // washed indigo
        Color(0xFFC65B3F), // madder
        Color(0xFF7A9A6D), // sage
        Color(0xFFB08948), // ochre
        Color(0xFF9A6D91), // mulberry
        Color(0xFF52918F), // teal wash
        Color(0xFFA96D5B), // clay
        Color(0xFF6D7FA8), // periwinkle
    )

    fun spoolFor(name: String?): Color {
        if (name.isNullOrBlank()) return Spools[0]
        var h = 0
        for (c in name) h = (h * 31 + c.code) and 0x7FFFFFFF
        return Spools[h % Spools.size]
    }
}

/**
 * One conversation background: an id, a label, and the stops it is drawn with in each colour
 * scheme.
 *
 * A one-element stop list is a solid; two or more is a vertical gradient. Collapsing the two
 * shapes into one means one code path at the call site — `ConversationScreen` reads [stopsFor]
 * and never asks which kind it has — one code path for `WallpaperContrastTest` to cover, no
 * sealed class, and no `when` anywhere. A sealed hierarchy would buy a type-level distinction
 * the renderer does not want to make.
 */
data class SkeinWallpaper(
    /** Stable, stored in `conversation.wallpaper` and `sync_state['wallpaper_default']`. */
    val id: String,
    /**
     * The chooser's cell label and its content description.
     *
     * A [StringResource], not a hardcoded literal: this object is not `@Composable`, but every
     * reader of it IS — `WallpaperCell`, the device-default row's summary and the wallpaper
     * sheet's own summary line all resolve it with `stringResource()` — so the one hardcoded
     * English name in a hub built entirely from string resources is fixed at the source rather
     * than papered over at each call site. `StringEscapesTest`'s "every locale declares
     * exactly the same keys" is what holds the Hindi translation to it.
     */
    val label: StringResource,
    val light: List<Color>,
    val dark: List<Color>,
) {
    fun stopsFor(darkTheme: Boolean): List<Color> = if (darkTheme) dark else light
}

/**
 * The curated set, drawn from [SkeinPalette]'s own families so the backgrounds look like this
 * product rather than like a stock colour picker: the linen and loom grounds, the washed indigo
 * of the dye, madder, and the muted `Spools` hues that already serve as avatar colours.
 */
object SkeinWallpapers {
    val ALL: List<SkeinWallpaper> = listOf(
        // --- solids: one stop --------------------------------------------------
        SkeinWallpaper("linen", Res.string.wallpaper_linen, listOf(Color(0xFF8C8A88)), listOf(Color(0xFF9A9997))),
        SkeinWallpaper("loom", Res.string.wallpaper_loom, listOf(Color(0xFF7F8AA8)), listOf(Color(0xFF9299AE))),
        SkeinWallpaper("indigo", Res.string.wallpaper_indigo, listOf(Color(0xFF6C8CBD)), listOf(Color(0xFF849BBD))),
        SkeinWallpaper("madder", Res.string.wallpaper_madder, listOf(Color(0xFFD46D51)), listOf(Color(0xFFD18774))),
        SkeinWallpaper("sage", Res.string.wallpaper_sage, listOf(Color(0xFF77926D)), listOf(Color(0xFF8B9F83))),
        SkeinWallpaper("ochre", Res.string.wallpaper_ochre, listOf(Color(0xFFA6854F)), listOf(Color(0xFFB0966B))),
        SkeinWallpaper("mulberry", Res.string.wallpaper_mulberry, listOf(Color(0xFFA87D9F)), listOf(Color(0xFFAE91A8))),
        SkeinWallpaper("teal", Res.string.wallpaper_teal, listOf(Color(0xFF5C9492)), listOf(Color(0xFF73A2A0))),
        // --- gradients: two stops, top to bottom -------------------------------
        SkeinWallpaper(
            "dusk",
            Res.string.wallpaper_dusk,
            listOf(Color(0xFF6A8ABA), Color(0xFFAC80A3)),
            listOf(Color(0xFF869CBD), Color(0xFFB496AD)),
        ),
        SkeinWallpaper(
            "ember",
            Res.string.wallpaper_ember,
            listOf(Color(0xFFD26B50), Color(0xFFAA8851)),
            listOf(Color(0xFFCF8774), Color(0xFFB2986F)),
        ),
        SkeinWallpaper(
            "tide",
            Res.string.wallpaper_tide,
            listOf(Color(0xFF5B9290), Color(0xFF7A956F)),
            listOf(Color(0xFF74A2A1), Color(0xFF90A388)),
        ),
    )

    fun byId(id: String?): SkeinWallpaper? = id?.let { stored -> ALL.firstOrNull { it.id == stored } }

    /** The whole resolution rule: conversation override, else global default, else none. */
    fun resolve(conversationWallpaperId: String?, globalDefaultId: String?): SkeinWallpaper? =
        byId(conversationWallpaperId) ?: byId(globalDefaultId)
}

val SkeinLightColors: ColorScheme = lightColorScheme(
    primary = SkeinPalette.Indigo,
    onPrimary = Color.White,
    primaryContainer = SkeinPalette.Indigo,
    onPrimaryContainer = Color.White,
    secondary = SkeinPalette.Madder,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF6E3DC),
    onSecondaryContainer = Color(0xFF6E2F1E),
    background = SkeinPalette.Linen,
    onBackground = SkeinPalette.InkOnLinen,
    surface = SkeinPalette.Linen,
    onSurface = SkeinPalette.InkOnLinen,
    surfaceVariant = Color(0xFFF1EDE6),
    onSurfaceVariant = SkeinPalette.FadedOnLinen,
    surfaceContainer = SkeinPalette.LinenRaised,
    surfaceContainerLowest = SkeinPalette.LinenRaised,
    surfaceContainerLow = SkeinPalette.LinenRaised,
    surfaceContainerHigh = SkeinPalette.LinenRaised,
    surfaceContainerHighest = Color(0xFFF1EDE6),
    outline = SkeinPalette.LinenLine,
    outlineVariant = SkeinPalette.LinenLine,
    error = Color(0xFFA33B2A),
    onError = Color.White,
)

val SkeinDarkColors: ColorScheme = darkColorScheme(
    primary = SkeinPalette.IndigoBright,
    onPrimary = Color.White,
    primaryContainer = SkeinPalette.Indigo,
    onPrimaryContainer = SkeinPalette.ThreadOnLoom,
    secondary = SkeinPalette.Madder,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF4A2A20),
    onSecondaryContainer = Color(0xFFF0C9BD),
    background = SkeinPalette.Loom,
    onBackground = SkeinPalette.ThreadOnLoom,
    surface = SkeinPalette.Loom,
    onSurface = SkeinPalette.ThreadOnLoom,
    surfaceVariant = SkeinPalette.LoomRaised,
    onSurfaceVariant = SkeinPalette.FadedOnLoom,
    surfaceContainer = SkeinPalette.LoomRaised,
    surfaceContainerLowest = SkeinPalette.Loom,
    surfaceContainerLow = SkeinPalette.LoomRaised,
    surfaceContainerHigh = Color(0xFF232735),
    surfaceContainerHighest = Color(0xFF232735),
    outline = SkeinPalette.LoomLine,
    outlineVariant = SkeinPalette.LoomLine,
    error = Color(0xFFE07A5F),
    onError = Color(0xFF3A130A),
)

/** Weights carry the hierarchy; one family keeps the app one voice. */
fun skeinTypography(family: FontFamily?): Typography {
    val f = family ?: FontFamily.Default
    fun style(size: Int, weight: FontWeight, height: Int, spacing: Float = 0f) = TextStyle(
        fontFamily = f,
        fontSize = size.sp,
        fontWeight = weight,
        lineHeight = height.sp,
        letterSpacing = spacing.sp,
    )
    return Typography(
        headlineLarge = style(28, FontWeight.ExtraBold, 34, (-0.5f)),
        headlineMedium = style(24, FontWeight.ExtraBold, 30, (-0.4f)),
        titleLarge = style(20, FontWeight.ExtraBold, 26, (-0.3f)),
        titleMedium = style(16, FontWeight.SemiBold, 22),
        titleSmall = style(14, FontWeight.SemiBold, 20),
        bodyLarge = style(16, FontWeight.Normal, 23),
        bodyMedium = style(14, FontWeight.Normal, 20),
        bodySmall = style(12, FontWeight.Normal, 17),
        labelLarge = style(14, FontWeight.SemiBold, 20),
        labelMedium = style(12, FontWeight.SemiBold, 16, 0.2f),
        labelSmall = style(11, FontWeight.Medium, 14, 0.3f),
    )
}

val SkeinShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(6.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
)

/**
 * The message bubbles' own palette, provided by [SkeinTheme] through [LocalBubbleColors].
 *
 * @property quoteTintAlpha the quote block's fill is the side's content colour at this alpha.
 */
@Immutable
data class SkeinBubbleColors(
    val mineFill: Color,
    val onMine: Color,
    val mineMeta: Color,
    val theirsFill: Color,
    val theirsBorder: Color,
    val onTheirs: Color,
    val theirsMeta: Color,
    val tickRead: Color,
    val linkOnMine: Color,
    val linkOnTheirs: Color,
    val quoteTintAlpha: Float,
    val selectionTint: Color,
    val highlightTint: Color,
    val reactionPill: Color,
    val reactionPillBorder: Color,
    val chipFill: Color,
    val onChip: Color,
    /**
     * A failed message's tick and "Not sent" on my own fill: the scheme's error red is 1.8:1
     * on the light navy and 3.1:1 on the dark; this pale red is 7.1 and 5.5.
     */
    val failedOnMine: Color,
) {
    companion object {
        val Light = SkeinBubbleColors(
            mineFill = SkeinPalette.Indigo,
            onMine = Color.White,
            mineMeta = Color(0xFFC9D1E8),
            theirsFill = SkeinPalette.LinenRaised,
            theirsBorder = SkeinPalette.LinenLine,
            onTheirs = SkeinPalette.InkOnLinen,
            theirsMeta = SkeinPalette.FadedOnLinen,
            tickRead = Color(0xFF4FB6E8),
            linkOnMine = Color(0xFFA9C8FF),
            linkOnTheirs = Color(0xFF2E4E9E),
            quoteTintAlpha = 0.10f,
            selectionTint = SkeinPalette.Indigo.copy(alpha = 0.14f),
            highlightTint = SkeinPalette.Madder.copy(alpha = 0.18f),
            reactionPill = SkeinPalette.LinenRaised,
            reactionPillBorder = SkeinPalette.Linen,
            chipFill = SkeinPalette.LinenRaised.copy(alpha = 0.92f),
            // A step darker than FadedOnLinen: over a wallpaper the 92% chip lets enough
            // through that FadedOnLinen read 4.42 to 4.46:1; this reads 4.8 on the worst.
            onChip = Color(0xFF716B64),
            failedOnMine = Color(0xFFFFB4AB),
        )

        /** Dark sent and received measure 1.6:1 apart; they were 1.24. */
        val Dark = SkeinBubbleColors(
            mineFill = Color(0xFF2B4580),
            onMine = Color(0xFFECEEF5),
            mineMeta = Color(0xFFB8C3E0),
            theirsFill = Color(0xFF232735),
            theirsBorder = Color.Transparent,
            onTheirs = SkeinPalette.ThreadOnLoom,
            theirsMeta = Color(0xFFA3A7B3),
            tickRead = Color(0xFF4FB6E8),
            linkOnMine = Color(0xFFA9C8FF),
            linkOnTheirs = Color(0xFF8FA8E8),
            quoteTintAlpha = 0.12f,
            selectionTint = SkeinPalette.IndigoBright.copy(alpha = 0.22f),
            highlightTint = SkeinPalette.Madder.copy(alpha = 0.26f),
            reactionPill = Color(0xFF2A2E3A),
            reactionPillBorder = SkeinPalette.Loom,
            chipFill = SkeinPalette.LoomRaised.copy(alpha = 0.92f),
            onChip = Color(0xFFB9BCC6),
            // Material's error tone for a dark ground, the same on both schemes' sent fills.
            failedOnMine = Color(0xFFFFB4AB),
        )
    }
}

/** The bubble palette for the current scheme; [SkeinTheme] provides it. */
val LocalBubbleColors = staticCompositionLocalOf { SkeinBubbleColors.Light }

@Composable
fun SkeinTheme(fontFamily: FontFamily? = null, darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) SkeinDarkColors else SkeinLightColors,
        typography = skeinTypography(fontFamily),
        shapes = SkeinShapes,
    ) {
        CompositionLocalProvider(
            LocalBubbleColors provides if (darkTheme) SkeinBubbleColors.Dark else SkeinBubbleColors.Light,
            content = content,
        )
    }
}

@Composable
fun DarkSurface(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = SkeinDarkColors, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
        CompositionLocalProvider(LocalBubbleColors provides SkeinBubbleColors.Dark, content = content)
    }
}

/** The connection state the thread renders. */
enum class ThreadState { Live, Weaving, Frayed }

/**
 * The signature: connectivity as a literal thread. Flat and quiet when [ThreadState.Live], a
 * slow travelling weave while [ThreadState.Weaving], frayed to dashes when
 * [ThreadState.Frayed]. 2dp tall, sits directly under the app bar; it replaces every spinner
 * the top level would otherwise need.
 */
@Composable
fun SyncThread(state: ThreadState, modifier: Modifier = Modifier) {
    // Clipped: the weave runs a wavelength past each end, which spilled a line beside a narrow
    // slot. The same slot in every state, so the layout never changes with it.
    val slot = modifier.fillMaxWidth().height(3.dp).clipToBounds()
    when (state) {
        ThreadState.Live -> {
            val color = MaterialTheme.colorScheme.outline
            Canvas(slot) {
                val midY = size.height / 2f
                drawLine(color = color, start = Offset(0f, midY), end = Offset(size.width, midY), strokeWidth = 1.5f)
            }
        }

        ThreadState.Frayed -> {
            val color = MaterialTheme.colorScheme.secondary
            Canvas(slot) {
                val midY = size.height / 2f
                drawLine(
                    color = color,
                    start = Offset(0f, midY),
                    end = Offset(size.width, midY),
                    strokeWidth = 2f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 10f)),
                )
            }
        }

        ThreadState.Weaving -> WeavingThread(MaterialTheme.colorScheme.primary, slot)
    }
}

/** [SyncThread]'s weave, which owns the one infinite transition. */
@Composable
private fun WeavingThread(color: Color, modifier: Modifier) {
    val transition = rememberInfiniteTransition(label = "thread")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1400, easing = LinearEasing)),
        label = "phase",
    )
    Canvas(modifier) {
        val midY = size.height / 2f
        // A murmur, not a squiggle: amplitude under a density-independent pixel, long
        // wavelength, hairline stroke. The motion reads at a glance and disappears from
        // attention a moment later — a status, not an ornament.
        val path = Path()
        val wavelength = 90f
        val amp = size.height * 0.28f
        val shift = phase * wavelength
        path.moveTo(-wavelength, midY)
        var x = -wavelength
        val twoPi = (2.0 * PI).toFloat()
        while (x <= size.width + wavelength) {
            val y = midY + amp * sin(((x + shift) / wavelength) * twoPi)
            path.lineTo(x, y)
            x += 4f
        }
        drawPath(path, color.copy(alpha = 0.75f), style = Stroke(width = 1.5f))
    }
}

/**
 * The onboarding line weight, in dp, and the reason it is dp rather than figure units.
 *
 * The first version passed a bare `2.6f` to `drawPath`, whose units are PIXELS, while the
 * points around it had just been multiplied by a fit scale of about eleven.
 */
private val FIGURE_STROKE = 2.6.dp

/**
 * The warm strand, a little heavier so it reads as picked out rather than merely coloured.
 */
private val FIGURE_STROKE_WARM = 3.4.dp

/**
 * About 40% of a typical phone's onboarding page height — an explicit cap rather than a
 * fraction of the actual viewport, because the figure has no `BoxWithConstraints` of its own
 * to read that from, and a fixed cap is what keeps it from claiming the whole page in
 * landscape or at a large font scale.
 */
private val WELCOME_FIGURE_MAX_HEIGHT = 280.dp

/**
 * The figure for one onboarding page, drawn in the app mark's own thread vocabulary.
 *
 * It lives here beside [SyncThread] rather than in `Screens.kt` because it is identity, not
 * product: the same wound thread, the same one-warm-strand rule, the same refusal to ship a
 * raster that has to pick a side on Linen or Loom. `ThreadFigures` holds the geometry and says
 * why; this only strokes what that returns.
 */
@Composable
internal fun WelcomeFigure(page: Int) {
    val thread = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.secondary
    val quiet = thread.copy(alpha = 0.32f)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(max = WELCOME_FIGURE_MAX_HEIGHT)
            .aspectRatio(ThreadFigures.FRAME_WIDTH / ThreadFigures.FRAME_HEIGHT, matchHeightConstraintsFirst = true),
        contentAlignment = Alignment.Center,
    ) {
        when (page) {
            0 -> SearchFigure(quiet, accent)
            1 -> BranchFigure(thread, accent)
            else -> GatheredFigure(quiet, accent)
        }
    }
}

/** Everything ever said, and the one strand picked out of it. */
@Composable
private fun SearchFigure(quiet: Color, accent: Color) {
    val (coil, highlight) = remember { ThreadFigures.searchFigure() }
    Canvas(Modifier.fillMaxSize()) {
        val place = fitToCanvas(coil, size)
        strokeRun(coil.map(place), quiet, FIGURE_STROKE.toPx())
        strokeRun(coil.slice(highlight).map(place), accent, FIGURE_STROKE_WARM.toPx())
    }
}

/** A line that leaves the main flow and comes back to it. */
@Composable
private fun BranchFigure(thread: Color, accent: Color) {
    val (main, branch) = remember { ThreadFigures.branchFigure() }
    Canvas(Modifier.fillMaxSize()) {
        val place = fitToCanvas(main + branch, size)
        strokeRun(main.map(place), thread, FIGURE_STROKE.toPx())
        strokeRun(branch.map(place), accent, FIGURE_STROKE_WARM.toPx())
    }
}

/** Many threads, combed into order. */
@Composable
private fun GatheredFigure(quiet: Color, accent: Color) {
    val strands = remember { ThreadFigures.gatheredFigure() }
    Canvas(Modifier.fillMaxSize()) {
        val place = fitToCanvas(strands.flatten(), size)
        strands.forEachIndexed { i, strand ->
            val warm = i == strands.size / 2
            val ink = if (warm) accent else quiet
            strokeRun(strand.map(place), ink, (if (warm) FIGURE_STROKE_WARM else FIGURE_STROKE).toPx())
        }
    }
}

/**
 * Scale and centre a figure into the canvas it is drawn on.
 *
 * The figures are computed in the icon generator's own units so their parameters can be copied
 * from `tools/make_icon.py` and compared against it. Fitting happens here, once, on the WHOLE
 * figure at a time: scaling each run separately would let the branch and the thread it leaves
 * land on different scales and stop meeting, which is the one property `ThreadFiguresTest`
 * asserts about that figure.
 */
private fun fitToCanvas(all: List<Offset>, size: Size, pad: Float = 8f): (Offset) -> Offset {
    val minX = all.minOf { it.x }
    val minY = all.minOf { it.y }
    val spanX = (all.maxOf { it.x } - minX).coerceAtLeast(0.001f)
    val spanY = (all.maxOf { it.y } - minY).coerceAtLeast(0.001f)
    val scale = minOf((size.width - pad * 2) / spanX, (size.height - pad * 2) / spanY)
    val offX = (size.width - spanX * scale) / 2f
    val offY = (size.height - spanY * scale) / 2f
    return { p -> Offset(offX + (p.x - minX) * scale, offY + (p.y - minY) * scale) }
}

/**
 * Stroke a run of points as one continuous thread, round-capped and round-joined like the
 * mark.
 */
private fun DrawScope.strokeRun(points: List<Offset>, color: Color, width: Float) {
    if (points.size < 2) return
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}
