package chat.skein.format

/** Inline formatting — `bold`, `_italic_`, `~strike~`, `` `mono` ``. */
object Markdown {

    /**
     * The body as a flat list of runs, maximal and never empty (D-MERGE, D-EMPTY).
     *
     * The two early exits are not optimisations of the algorithm, they are the algorithm: a
     * body with no marker character in it cannot contain a span, so there is one run and no
     * URL scan. That is the overwhelmingly common case — every message anyone has ever sent
     * this app — and it costs one pass and no allocation beyond the list.
     */
    fun parse(body: String): List<Run> = parse(body, null)

    /**
     * [parse], optionally recording where each span's marker pair sat in [body] — `open` at an
     * even index of [pairs] and its `close` at the next.
     *
     * The collector is null for every render: a bubble wants runs and nothing else, and a null
     * check per span found is the whole cost of carrying it. [isPair] is the one caller that
     * passes a list, because the composer's question — *"are these two characters a real pair,
     * or two literal markers that happen to sit around the selection?"* — is one only the
     * parse can answer, and answering it from the run list alone is impossible: the runs carry
     * the text a span holds, never the offsets of the markers that made it.
     */
    private fun parse(body: String, pairs: MutableList<Int>?): List<Run> {
        if (body.isEmpty()) return emptyList()
        if (!hasMarker(body)) return listOf(Run(body))
        val out = ArrayList<Run>(INITIAL_RUNS)
        val failed = IntArray(FAILED_SLOTS) { NO_RECORD }
        scan(body, urlMask(body), lineBreaks(body), 0, body.length, NONE, out, failed, pairs)
        return out
    }

    /**
     * The same grammar with the runs thrown away — for every surface that shows text without
     * styling: the chat-list preview, the notification line, a quotation.
     *
     * Defined as the concatenation of [parse]'s runs rather than as a second stripper, so a
     * preview and a bubble can never disagree about what a marker was. An unmatched marker
     * survives, because it never formed a span: a preview must not lose a character the user
     * typed.
     */
    fun plain(body: String): String = if (!hasMarker(body)) body else parse(body).joinToString("") { it.text }

    /**
     * The composer's half of the same four characters: wrap the selection in a marker pair, or
     * unwrap it if it is already wrapped.
     *
     * Pure, and stated over a string and two offsets rather than over a `TextFieldValue`, so
     * the round trip — wrap, press again, unwrap — is an ordinary unit test instead of
     * something only a device can prove. It lives beside the grammar because both are answers
     * to "what do these four characters mean", and a fifth marker would be added to one file.
     */
    fun toggleMarker(text: String, start: Int, end: Int, marker: Char): Wrapped {
        if (isPair(text, start - 1, end, marker)) {
            return Wrapped(text.removeRange(end, end + 1).removeRange(start - 1, start), start - 1, end - 1)
        }
        if (isPair(text, start, end - 1, marker)) {
            return Wrapped(text.removeRange(end - 1, end).removeRange(start, start + 1), start, end - MARKER_PAIR)
        }
        val wrapped = text.substring(0, start) + marker + text.substring(start, end) + marker + text.substring(end)
        return Wrapped(wrapped, start + 1, end + 1)
    }

    /**
     * Whether [text] reads [open] and [close] as one span's marker pair — the composer's
     * question, answered by the same parse the bubble is drawn from.
     *
     * The two indices must be the pair of a single span, not merely two markers the parser
     * consumed: in `a b` the outer two are both span markers and pairing them would delete one
     * asterisk from each of two spans.
     */
    private fun isPair(text: String, open: Int, close: Int, marker: Char): Boolean {
        if (open < 0 || close <= open || close >= text.length) return false
        if (text[open] != marker || text[close] != marker) return false
        val pairs = ArrayList<Int>()
        parse(text, pairs)
        var at = 0
        while (at < pairs.size) {
            if (pairs[at] == open && pairs[at + 1] == close) return true
            at += MARKER_PAIR
        }
        return false
    }

    // --- the scan ---------------------------------------------------------------

    /**
     * One pass over `[from, to)` with [styles] active, appending to [out].
     *
     * Recursion is bounded at three deep by construction: a style opens only when it is not
     * already active, there are three nestable styles, and monospace nests nothing.
     */
    @Suppress("LongParameterList")
    private fun scan(
        body: String,
        opaque: BooleanArray?,
        breaks: IntArray?,
        from: Int,
        to: Int,
        styles: Int,
        out: MutableList<Run>,
        failed: IntArray,
        pairs: MutableList<Int>?,
    ) {
        var start = from
        var i = from
        while (i < to) {
            val style = styleOf(body[i])
            if (canOpen(body, opaque, i, styles, style)) {
                // A span may not contain a line break, so the search is BOUNDED at the next
                // one rather than stopped by it. The two look the same from one opener and are
                // not the same at all from a thousand — see [findCloser].
                val limit = if (breaks == null) to else minOf(to, breaks[i + 1])
                val closer = findCloser(body, opaque, i, limit, style, failed)
                if (closer >= 0) {
                    emit(out, body, start, i, styles)
                    pairs?.add(i)
                    pairs?.add(closer)
                    // Monospace content is emitted VERBATIM as one run (D-MONO-ISOLATED):
                    // inside backticks every other marker is literal, which is the thing
                    // monospace is for.
                    if (style == MONO) {
                        emit(out, body, i + 1, closer, MONO)
                    } else {
                        scan(body, opaque, breaks, i + 1, closer, styles or style, out, failed, pairs)
                    }
                    i = closer + 1
                    start = i
                    continue
                }
            }
            i++
        }
        emit(out, body, start, to, styles)
    }

    /**
     * Whether the marker at [i] opens a span.
     *
     * Split out of [scan]'s `while` for detekt's `ComplexCondition`, and it reads better as the
     * five separate rules it is: not opaque (inside a URL), its style not already active
     * (D-NEST), monospace only from the top level (D-MONO-ISOLATED), not touching another of the
     * same character (D-DOUBLE), and flanked correctly.
     */
    private fun canOpen(body: String, opaque: BooleanArray?, i: Int, styles: Int, style: Int): Boolean {
        if (style == NONE || opaque?.get(i) == true) return false
        if (styles and style != 0) return false
        if (style == MONO && styles != NONE) return false
        if (touchesSame(body, i)) return false
        // "at the start of the body or preceded by whitespace or an opening flank, and
        // followed by a non-space". End of body is therefore never an opener: there is nothing
        // after it.
        val precededOk = i == 0 || isSpace(body[i - 1]) || body[i - 1] in OPENING_FLANK
        return precededOk && i + 1 < body.length && !isSpace(body[i + 1])
    }

    /**
     * The first valid closer for the marker at [from], or -1 (D-FIRST-CLOSER).
     *
     * Leftmost wins, and the choice is made before the content is parsed, so a span's content
     * is always exactly what its opener selected and `a _b c_` is bold `a _b` with a literal
     * tail. Any "better match" rule needs backtracking, and backtracking is where two
     * implementations drift apart.
     */
    private fun findCloser(body: String, opaque: BooleanArray?, from: Int, to: Int, style: Int, failed: IntArray): Int {
        val slot = slotOf(style)
        if (failed[slot] != NO_RECORD && from + 1 >= failed[slot] && to <= failed[slot + 1]) return -1
        val marker = body[from]
        var j = from + 1
        while (j < to) {
            if (body[j] == marker && canClose(body, opaque, j)) return j
            j++
        }
        // EVERY exit that found nothing records, because every one of them scanned its whole
        // range: the loop above is bounded, so there is no "gave up early" case to leave out.
        failed[slot] = from + 1
        failed[slot + 1] = to
        return -1
    }

    /**
     * Where a style's failed-search record lives in the flat [IntArray]: `from` at `slot` and
     * `limit` at `slot + 1`, four pairs in eight ints. A flat array rather than a map because
     * the set of markers is closed and this is on the hot path of every body carrying one.
     */
    private fun slotOf(style: Int): Int = when (style) {
        BOLD -> 0
        ITALIC -> 2
        STRIKE -> 4
        else -> 6
    }

    /**
     * The index of the first line break at or after each position, computed once from the right
     * — the bound [scan] gives every closer search, so a span can never cross a break.
     *
     * Looked up rather than re-scanned for, and that is the whole reason it is an array: a
     * `while` that walked forward to the next break would put the O(n) factor back exactly
     * where [findCloser]'s memo took it out. `next[length]` is `length`, so an opener on the
     * last line is bounded by the end of the body.
     */
    private fun lineBreaks(body: String): IntArray? {
        if (!body.any { it == '\n' || it == '\r' }) return null
        val next = IntArray(body.length + 1)
        next[body.length] = body.length
        for (i in body.length - 1 downTo 0) {
            next[i] = if (body[i] == '\n' || body[i] == '\r') i else next[i + 1]
        }
        return next
    }

    /** "preceded by a non-space and followed by whitespace, a closing flank or the end". */
    private fun canClose(body: String, opaque: BooleanArray?, j: Int): Boolean {
        if (opaque?.get(j) == true || touchesSame(body, j)) return false
        if (isSpace(body[j - 1])) return false
        return j + 1 == body.length || isSpace(body[j + 1]) || body[j + 1] in CLOSING_FLANK
    }

    /**
     * D-DOUBLE: a marker character touching another of the same character never opens and never
     * closes, which is what makes `not bold`, `~~x~~` and `23` literal.
     *
     * Judged against the neighbours in the whole body, never against the enclosing span's edges
     * (D-FLANK-BODY) — one set of rules for one question, which is what lets `_both_` work
     * without a second rule about span boundaries.
     */
    private fun touchesSame(body: String, i: Int): Boolean {
        val c = body[i]
        return (i > 0 && body[i - 1] == c) || (i + 1 < body.length && body[i + 1] == c)
    }

    private fun emit(out: MutableList<Run>, body: String, from: Int, to: Int, styles: Int) {
        if (from >= to) return
        val text = body.substring(from, to)
        val last = out.lastOrNull()
        if (last != null && bitsOf(last) == styles) {
            out[out.lastIndex] = last.copy(text = last.text + text)
        } else {
            out.add(
                Run(
                    text = text,
                    bold = styles and BOLD != 0,
                    italic = styles and ITALIC != 0,
                    strike = styles and STRIKE != 0,
                    mono = styles and MONO != 0,
                ),
            )
        }
    }

    // --- URL runs ---------------------------------------------------------------

    fun urlRanges(text: String): List<IntRange> {
        val mask = urlMask(text) ?: return emptyList()
        val ranges = mutableListOf<IntRange>()
        var i = 0
        while (i < mask.size) {
            if (!mask[i]) {
                i++
                continue
            }
            val start = i
            while (i < mask.size && mask[i]) i++
            ranges += start until i
        }
        return ranges
    }

    /** The opaque stretches: every index inside a URL, which can neither open nor close. */
    private fun urlMask(body: String): BooleanArray? {
        if (!body.contains("://")) return null
        val mask = BooleanArray(body.length)
        var i = 0
        while (i < body.length) {
            val scheme = schemeAt(body, i)
            if (scheme == 0) {
                i++
                continue
            }
            var end = i + scheme
            while (end < body.length && !endsUrl(body[end])) end++
            while (end > i + scheme && body[end - 1] in URL_TRIM) end--
            for (k in i until end) mask[k] = true
            i = end
        }
        return mask
    }

    /**
     * The scheme's length at [i], or 0. Case-insensitive, matching the `i` flag on the server's
     * own pattern (D-SCHEME-CASE): `HTTPS://EX.COM/A_B` is a URL and is opaque.
     */
    private fun schemeAt(body: String, i: Int): Int = when {
        matchesAscii(body, i, "https://") -> HTTPS_SCHEME
        matchesAscii(body, i, "http://") -> HTTP_SCHEME
        else -> 0
    }

    /**
     * [prefix] at [i], comparing with an ASCII-only fold: `A`–`Z` map to `a`–`z` and nothing
     * else does. [prefix] is lower-case by construction — both call sites above are literals.
     */
    private fun matchesAscii(body: String, i: Int, prefix: String): Boolean {
        if (i + prefix.length > body.length) return false
        for (step in prefix.indices) {
            if (lowerAscii(body[i + step]) != prefix[step]) return false
        }
        return true
    }

    private fun lowerAscii(c: Char): Char = if (c in 'A'..'Z') c + ASCII_CASE_GAP else c

    // --- the sets, closed and grown by hand -------------------------------------

    private fun styleOf(c: Char): Int = when (c) {
        '*' -> BOLD
        '_' -> ITALIC
        '~' -> STRIKE
        '`' -> MONO
        else -> NONE
    }

    private fun hasMarker(body: String): Boolean = body.any { styleOf(it) != NONE }

    private fun bitsOf(run: Run): Int = (if (run.bold) BOLD else 0) or
        (if (run.italic) ITALIC else 0) or
        (if (run.strike) STRIKE else 0) or
        (if (run.mono) MONO else 0)

    private fun isSpace(c: Char): Boolean = when (c) {
        // Written as ESCAPES, never as literals. A raw U+00A0 or U+2028 in source is invisible
        // in every editor and every diff, and a well-meaning "normalise the whitespace in this
        // file" pass would silently change the grammar.
        '\u0009', '\u000A', '\u000B', '\u000C', '\u000D', '\u0020',
        '\u00A0', '\u1680', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
        -> true

        // U+2000 EN QUAD through U+200A HAIR SPACE, the one contiguous stretch in the set.
        else -> c in '\u2000'..'\u200A'
    }

    /**
     * What may precede an opener. The four markers are in it because nesting needs them: in
     * `*_both_*` the inner `_` is preceded by `*`.
     */
    private const val OPENING_FLANK = "([{<\"'“‘*_~`"

    /**
     * What may follow a closer. Deliberately not the mirror of [OPENING_FLANK] — a closer is
     * followed by the punctuation that ends a phrase, an opener preceded by what starts one.
     * The Devanagari danda U+0964 and double danda U+0965 are in it because the app ships
     * Hindi, so `*नमस्ते*।` must bold.
     */
    private const val CLOSING_FLANK = ".,;:!?-)]}>\"'”’…—–।॥*_~`"

    /** A URL run ends at one of these, as it does at whitespace. The server's own pattern. */
    private const val URL_STOP = "<>\"'"

    /**
     * Where a URL run stops: whitespace, one of [URL_STOP], or a bidi control (D-URL-BIDI).
     */
    private fun endsUrl(c: Char): Boolean = isSpace(c) || c in URL_STOP || isBidiControl(c)

    /**
     * D-URL-BIDI: a URL run ends at a bidi control, as it does at whitespace. A U+202E inside
     * a link would reverse the rest of it on screen while a tap opened what it really says.
     * The set is the server's `Text::FORBIDDEN` bidi set plus the two marks, written as
     * escapes for [isSpace]'s reason.
     */
    private fun isBidiControl(c: Char): Boolean = c == '\u200E' || c == '\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    /**
     * Given back from the end of a URL run, repeatedly. The first eleven are the server's
     * `rtrim` list; the last four are D-URL-TRIM's addition.
     */
    private const val URL_TRIM = ".,;:!?)]}'\"*_~`"

    private const val NONE = 0
    private const val BOLD = 1
    private const val ITALIC = 2
    private const val STRIKE = 4
    private const val MONO = 8

    private const val HTTP_SCHEME = 7
    private const val HTTPS_SCHEME = 8
    private const val MARKER_PAIR = 2

    /** `'a' - 'A'`, written as the number it is so the fold reads as an ASCII table. */
    private const val ASCII_CASE_GAP = 32

    /** Two ints — `from` and `limit` — for each of the four markers. */
    private const val FAILED_SLOTS = 8

    /**
     * No failed search recorded for that marker yet. Not a valid index, so it cannot answer.
     */
    private const val NO_RECORD = -1

    /** Most bodies are one run and almost none are more than a handful. */
    private const val INITIAL_RUNS = 4
}

/** One styled stretch of a body. */
data class Run(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strike: Boolean = false,
    val mono: Boolean = false,
)

/** [Markdown.toggleMarker]'s result: the new text and where the selection lands in it. */
data class Wrapped(val text: String, val start: Int, val end: Int)
