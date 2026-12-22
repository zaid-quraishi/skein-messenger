package chat.skein.search

/**
 * A body excerpt around the first matching term, plus the spans to emphasise within the
 * returned string.
 *
 * They exist on exactly one of the two executors. A server-only hit would need a second
 * implementation, and the two would disagree visibly — in a single merged list where a local
 * hit and a server hit sit next to each other, one highlighted one way and one another.
 *
 * @return the excerpt (ellipsised where it was cut) and the ranges to emphasise in that
 *   excerpt, never in the original body.
 */
fun snippetOf(body: String, terms: List<String>, window: Int = 120): Pair<String, List<IntRange>> {
    val hits = terms.filter { it.isNotEmpty() }
        .flatMap { term -> prefixHits(body, term) }
        .sortedBy { it.first }
    if (hits.isEmpty()) return body.take(window).let { if (it.length < body.length) "$it…" else it } to emptyList()

    // Centre the window on the first hit, then clamp — so a match near either end still fills
    // the window rather than leaving it half empty.
    val first = hits.first().first
    var start = (first - window / 2).coerceAtLeast(0)
    var end = (start + window).coerceAtMost(body.length)
    start = (end - window).coerceAtLeast(0)

    val prefix = if (start > 0) "…" else ""
    val suffix = if (end < body.length) "…" else ""
    val shift = prefix.length - start
    val spans = hits.filter { it.first >= start && it.last < end }.map { it.first + shift..it.last + shift }
    return prefix + body.substring(start, end) + suffix to spans
}

/**
 * Occurrences of [term] at a word start, case-insensitive — the prefix rule, approximated.
 */
private fun prefixHits(body: String, term: String): List<IntRange> {
    val hits = mutableListOf<IntRange>()
    var i = body.indexOf(term, ignoreCase = true)
    while (i >= 0) {
        if (i == 0 || !body[i - 1].isLetterOrDigit()) hits += i until i + term.length
        i = body.indexOf(term, startIndex = i + 1, ignoreCase = true)
    }
    return hits
}
