package chat.skein.ui

import chat.skein.format.Markdown

/** What a link opens. */
enum class LinkKind { Url, Email, Phone }

/**
 * One link in a body: where it is, what kind, and the URI a tap opens (`https:`, `mailto:`,
 * `tel:`).
 */
data class LinkRun(val range: IntRange, val kind: LinkKind, val target: String)

/**
 * The links in [text], in order: URLs by the detector the server's unfurler and `Markdown`
 * share ([Markdown.urlRanges]); then email addresses and phone numbers outside them. Run on
 * the displayed text: URL runs are opaque to the markers, so they reach it verbatim.
 *
 * A phone number is 7 to 15 digits, which keeps out a card number, and the two date shapes the
 * pattern would otherwise read as a number are dropped. `7:15` and `20/09/2026` never match,
 * because `:` and `/` are outside the pattern.
 */
fun linkRuns(text: String): List<LinkRun> {
    val urls = Markdown.urlRanges(text).map { LinkRun(it, LinkKind.Url, text.substring(it)) }
    val taken = urls.map { it.range }.toMutableList()
    val emails = EMAIL.findAll(text)
        .filter { m -> taken.none { it.overlaps(m.range) } }
        .map { LinkRun(it.range, LinkKind.Email, "mailto:${it.value}") }
        .toList()
    taken += emails.map { it.range }
    val phones = PHONE.findAll(text)
        .filter { m -> taken.none { it.overlaps(m.range) } }
        .filter { it.value.count(Char::isDigit) in PHONE_DIGITS && !DATE.matches(it.value) }
        .map { m -> LinkRun(m.range, LinkKind.Phone, "tel:" + m.value.filter { it.isDigit() || it == '+' }) }
        .toList()
    return (urls + emails + phones).sortedBy { it.range.first }
}

private fun IntRange.overlaps(other: IntRange) = first <= other.last && other.first <= last

/**
 * [text] as every surface that draws message text draws it: each of its [linkRuns] inside a
 * left-to-right isolate. The chat-list preview, a notification line, a quote, a search result
 * and a poll option take it plainly; [styledBody] takes [LinkIsolates] for its spans, so the
 * bubble, the reply bar, the pin bar and the Select text sheet do too.
 */
fun isolateLinks(text: String): String {
    isolateCalls++
    return LinkIsolates(text).text
}

/** How many times [isolateLinks] ran in this process: a test seam for its cost. */
internal var isolateCalls = 0

/**
 * [text] with each of [links] inside a left-to-right isolate, U+2066 before it and U+2069
 * after, and where each of [text]'s characters landed. An override the sender put before a
 * link, U+202E, would otherwise reverse it: `https://evil.com/moc.knab//:sptth` read as
 * `https://bank.com/…` while a tap opened evil.com. An isolate's inside is laid out on its
 * own, so the link reads as it opens; the rest of the text keeps the direction its sender gave
 * it.
 */
internal class LinkIsolates(text: String, links: List<LinkRun> = linkRuns(text)) {
    private val starts = IntArray(links.size) { links[it].range.first }
    private val ends = IntArray(links.size) { links[it].range.last + 1 }

    val text: String = if (links.isEmpty()) {
        text
    } else {
        buildString(text.length + 2 * links.size) {
            var from = 0
            links.forEach { run ->
                append(text, from, run.range.first)
                append(LRI)
                append(text, run.range.first, run.range.last + 1)
                append(PDI)
                from = run.range.last + 1
            }
            append(text, from, text.length)
        }
    }

    /**
     * Where character [i] of the plain text is: past one LRI per link starting at or before
     * it, and one PDI per link ending at or before it.
     */
    fun at(i: Int): Int = i + starts.count { it <= i } + ends.count { it <= i }

    /** [range] of the plain text, where it landed. */
    fun at(range: IntRange): IntRange = at(range.first)..at(range.last)

    private companion object {
        const val LRI = '\u2066'
        const val PDI = '\u2069'
    }
}

/**
 * Bounded and anchored: a local part cannot start inside another, and each part has RFC 5321's
 * length cap, so a long token with no `@` is scanned in linear time. The unbounded pattern
 * backtracked from every start position, O(n²): 130 ms on a 4096-character token.
 */
private val EMAIL = Regex("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,253}\\.[A-Za-z]{2,63}")

/**
 * libphonenumber's leniency, which Android's Linkify follows: a number neither starts nor ends
 * inside a word, a `@handle` or an alphanumeric code (`SBIN0001234`).
 */
private val PHONE = Regex("(?<![\\w@+])\\+?\\d[\\d \\-()]{5,}\\d(?!\\w)")

/**
 * Dates the phone pattern would read as a number: ISO, day-month-year (dashed or spaced), and
 * a year range.
 */
private val DATE = Regex("\\d{4}[- ]\\d{1,2}[- ]\\d{1,2}|\\d{1,2}[- ]\\d{1,2}[- ]\\d{2,4}|\\d{4} ?- ?\\d{4}")
private val PHONE_DIGITS = 7..15
