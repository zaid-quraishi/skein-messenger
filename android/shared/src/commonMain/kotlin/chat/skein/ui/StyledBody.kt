package chat.skein.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import chat.skein.format.Markdown
import chat.skein.format.Run

/**
 * A body as it is drawn: the formatting runs and the `@handle` runs, in one pass.
 *
 * [Markdown.parse] knows nothing about mentions and never will — it takes one string and
 * nothing else, so the fixture can test it (D-MENTION-NONE). [mentionRuns] is applied
 * afterwards over the text the parser produced, which is what makes a handle inside a bold run
 * both bold and emboldened as a mention.
 */
fun styledBody(body: String, monoGround: Color, link: Color? = null): AnnotatedString = buildAnnotatedString {
    val runs = Markdown.parse(body)
    val text = if (runs.size == 1) runs[0].text else runs.joinToString("") { it.text }
    // Every link is isolated, coloured or not: the reply bar, the pin bar and the Select text
    // sheet draw a body without link colours, and the override reversed theirs.
    val links = linkRuns(text)
    val shown = LinkIsolates(text, links)
    append(shown.text)
    var at = 0
    runs.forEach { run ->
        val end = at + run.text.length
        if (end > at) spanFor(run, monoGround)?.let { addStyle(it, shown.at(at), shown.at(end - 1) + 1) }
        at = end
    }
    // Weight only, no colour: a fixed colour loses to one of the two bubble grounds, and weight
    // alone carries "this token is special" on both. A visual affordance — the server resolved
    // who was actually mentioned at send time, so nothing about meaning hangs on it.
    mentionRuns(text).forEach { range ->
        forEachRunSlice(runs, range) { run, from, to ->
            addStyle(SpanStyle(fontWeight = if (run.bold) FontWeight.Bold else FontWeight.SemiBold), shown.at(from), shown.at(to - 1) + 1)
        }
    }
    if (link != null) {
        links.forEach { run ->
            // The isolate's own two characters are part of the link, so a tap on either edge
            // opens it.
            val from = shown.at(run.range.first) - 1
            val to = shown.at(run.range.last) + 2
            addStyle(SpanStyle(color = link, textDecoration = TextDecoration.Underline), from, to)
            addStringAnnotation(LINK_TAG, run.target, from, to)
        }
    }
}

/**
 * [range] cut at every run boundary it crosses, each piece handed to [apply] with the run it
 * falls in.
 *
 * A handle can straddle a run: `*@as*ha` parses to `B[@as]` then `ha`, and what the reader sees
 * is one `@asha`. So the mention pass runs over the JOINED text — the string on screen — and is
 * split here, rather than being run per run, which would find the handle in neither half. The
 * web composes it the same way and for the same reason (`web/src/format/render.tsx`); it is the
 * one part of the rendering the shared fixture cannot see, because the fixture describes
 * `parse()` alone and this is the composition on top of it.
 */
private inline fun forEachRunSlice(runs: List<Run>, range: IntRange, apply: (Run, Int, Int) -> Unit) {
    var at = 0
    runs.forEach { run ->
        val runEnd = at + run.text.length
        val from = maxOf(range.first, at)
        val to = minOf(range.last + 1, runEnd)
        if (from < to) apply(run, from, to)
        at = runEnd
    }
}

/**
 * One run's style, or null when the run is plain — a null is cheaper than an empty [SpanStyle]
 * and it keeps the span list on an unformatted body empty, which is what almost every body is.
 *
 * Monospace is exclusive by grammar (D-MONO-ISOLATED), so it is the first branch and carries
 * no other attribute: a mono run can never be bold, and `MarkdownTest` asserts that on every
 * case.
 */
private fun spanFor(run: Run, monoGround: Color): SpanStyle? = when {
    run.mono -> SpanStyle(fontFamily = FontFamily.Monospace, background = monoGround)

    !run.bold && !run.italic && !run.strike -> null

    else -> SpanStyle(
        fontWeight = if (run.bold) FontWeight.Bold else null,
        fontStyle = if (run.italic) FontStyle.Italic else null,
        textDecoration = if (run.strike) TextDecoration.LineThrough else null,
    )
}

/**
 * The ground behind a monospace run: the CONTENT colour at a low alpha, never a fixed one.
 *
 * A bubble is drawn on `primaryContainer` when it is mine and on `surfaceVariant` when it is
 * not, and the pin bar on a third ground again — so any fixed tint is invisible on one of them
 * and clashes on another. Content-colour-at-alpha is legible on every ground in both themes by
 * construction, which is the same argument the mention weight and the search emphasis already
 * make for using weight rather than colour.
 */
const val MONO_GROUND_ALPHA: Float = 0.12f
