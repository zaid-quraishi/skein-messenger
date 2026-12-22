package chat.skein.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MultiContentMeasurePolicy
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlin.math.ceil

@Composable
internal fun TrailingMetaLayout(
    text: @Composable (onLayout: (TextLayoutResult) -> Unit) -> Unit,
    meta: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    // State, not a plain holder: a new body can lay out at exactly the size of the old one,
    // and then the text re-measures alone and nothing re-measures this layout. Reading the
    // result as state is what makes the meta's place follow the last line it is beside.
    val holder = remember { mutableStateOf<TextLayoutResult?>(null, referentialEqualityPolicy()) }
    val policy = remember(holder) { TrailingMetaPolicy(holder) }
    Layout(contents = listOf({ text { holder.value = it } }, meta), modifier = modifier, measurePolicy = policy)
}

/**
 * [TrailingMetaLayout]'s measure, and intrinsics that do not depend on the last layout.
 */
private class TrailingMetaPolicy(private val holder: State<TextLayoutResult?>) : MultiContentMeasurePolicy {

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int {
        val (text, meta) = measurables
        val metaWidth = meta.maxOfOrNull { it.maxIntrinsicWidth(height) } ?: 0
        return (text.maxOfOrNull { it.maxIntrinsicWidth(height) } ?: 0) + META_GAP.roundToPx() + metaWidth
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int {
        val (text, meta) = measurables
        return maxOf(text.maxOfOrNull { it.minIntrinsicWidth(height) } ?: 0, meta.maxOfOrNull { it.maxIntrinsicWidth(height) } ?: 0)
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        stackedHeight(measurables, width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        stackedHeight(measurables, width)

    /** The tallest it can be: the meta on a line of its own. */
    private fun stackedHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int {
        val (text, meta) = measurables
        return (text.maxOfOrNull { it.maxIntrinsicHeight(width) } ?: 0) + (meta.maxOfOrNull { it.maxIntrinsicHeight(width) } ?: 0)
    }

    override fun MeasureScope.measure(measurables: List<List<Measurable>>, constraints: Constraints): MeasureResult {
        val (textMeasurables, metaMeasurables) = measurables
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val textPlaceables = textMeasurables.map { it.measure(loose) }
        val metaPlaceable = metaMeasurables.firstOrNull()?.measure(Constraints())
        val textWidth = textPlaceables.maxOfOrNull { it.width } ?: 0
        val textHeight = textPlaceables.maxOfOrNull { it.height } ?: 0
        val layout = holder.value
        val gap = META_GAP.roundToPx()
        val metaWidth = metaPlaceable?.width ?: 0
        val metaHeight = metaPlaceable?.height ?: 0
        val inline = layout != null && layout.lineCount > 0 && run {
            val last = layout.lineCount - 1
            val start = layout.getLineStart(last)
            // The paragraph's direction and the run's at the line start: either one
            // right-to-left means the line's free space is at the other end.
            val ltr = layout.getParagraphDirection(start) == ResolvedTextDirection.Ltr &&
                layout.getBidiRunDirection(start) == ResolvedTextDirection.Ltr
            ltr && ceil(layout.getLineRight(last)).toInt() + gap + metaWidth <= constraints.maxWidth
        }
        val lastRight = if (inline) ceil(requireNotNull(layout).getLineRight(layout.lineCount - 1)).toInt() else 0
        val width = (if (inline) maxOf(textWidth, lastRight + gap + metaWidth) else maxOf(textWidth, metaWidth))
            .coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = (if (inline) maxOf(textHeight, metaHeight) else textHeight + metaHeight)
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        return layout(width, height) {
            textPlaceables.forEach { it.place(0, 0) }
            metaPlaceable?.place(width - metaWidth, height - metaHeight)
        }
    }
}

@Composable
internal fun BubbleTextColumn(
    name: @Composable () -> Unit,
    quote: @Composable () -> Unit,
    body: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Layout(contents = listOf(name, quote, body), modifier = modifier, measurePolicy = BubbleTextColumnPolicy)
}

/**
 * [BubbleTextColumn]'s measure: the body before the quote, and plain stacked intrinsics.
 */
private object BubbleTextColumnPolicy : MultiContentMeasurePolicy {

    override fun MeasureScope.measure(measurables: List<List<Measurable>>, constraints: Constraints): MeasureResult {
        val (name, quote, body) = measurables
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val names = name.map { it.measure(loose) }
        val quoteWish = quote.maxOfOrNull { it.maxIntrinsicWidth(Constraints.Infinity) } ?: 0
        val floor = maxOf(names.maxOfOrNull { it.width } ?: 0, quoteWish, constraints.minWidth).coerceAtMost(constraints.maxWidth)
        val bodies = body.map { it.measure(loose.copy(minWidth = floor)) }
        val width = maxOf(floor, bodies.maxOfOrNull { it.width } ?: 0)
        val quotes = quote.map { it.measure(loose.copy(minWidth = width, maxWidth = width)) }
        val stack = names + quotes + bodies
        val height = stack.sumOf { it.height }.coerceIn(constraints.minHeight, constraints.maxHeight)
        return layout(width, height) {
            var y = 0
            stack.forEach {
                it.placeRelative(0, y)
                y += it.height
            }
        }
    }

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int =
        measurables.flatten().maxOfOrNull { it.maxIntrinsicWidth(height) } ?: 0

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<List<IntrinsicMeasurable>>, height: Int): Int =
        measurables.flatten().maxOfOrNull { it.minIntrinsicWidth(height) } ?: 0

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        measurables.flatten().sumOf { it.maxIntrinsicHeight(width) }

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<List<IntrinsicMeasurable>>, width: Int): Int =
        measurables.flatten().sumOf { it.maxIntrinsicHeight(width) }
}

/** The space between the last word and the time. */
private val META_GAP = 6.dp
