package chat.skein.ui

/** How many whole-body decodes [codePoints] has made: a test seam for their cost. */
internal var codePointDecodes = 0

/**
 * How many emoji a body is made of, when it is only emoji and there are one to three of them;
 * null otherwise. Such a body draws large, with no bubble.
 *
 * A pure code-point scanner, because commonMain has no ICU `BreakIterator`.
 */
internal fun jumboEmojiCount(body: String?): Int? {
    if (body.isNullOrBlank()) return null
    // Read lazily, a code point at a time: ordinary text ends the scan at its first letter,
    // and a run of emoji at the fourth cluster, so the cost is a few code points, not the
    // body. It ran for every row of the window on every emission.
    var i = 0
    var clusters = 0
    while (i < body.length) {
        val cp = codePointAt(body, i)
        when {
            isWhitespace(cp) -> {
                i += charCount(cp)
                continue
            }

            isKeycapBase(cp) -> {
                var j = i + charCount(cp)
                if (j < body.length && codePointAt(body, j) == VS16) j++
                if (j >= body.length || codePointAt(body, j) != KEYCAP) return null
                i = j + 1
            }

            isRegional(cp) -> {
                i += charCount(cp)
                if (i < body.length) codePointAt(body, i).takeIf(::isRegional)?.let { i += charCount(it) }
            }

            isPictographic(cp) -> i = afterClusterIn(body, i + charCount(cp))

            else -> return null
        }
        clusters++
        if (clusters > MAX_JUMBO) return null
    }
    return clusters.takeIf { it in 1..MAX_JUMBO }
}

/** The index after the modifiers and ZWJ-joined bases that follow a base at `from - 1`. */
private fun afterCluster(cps: IntArray, from: Int): Int {
    var i = from
    while (i < cps.size) {
        val cp = cps[i]
        i = when {
            cp == VS16 || isSkinTone(cp) || isTag(cp) -> i + 1
            cp == ZWJ && i + 1 < cps.size && isPictographic(cps[i + 1]) -> i + 2
            else -> return i
        }
    }
    return i
}

private fun afterClusterIn(text: String, from: Int): Int {
    var i = from
    while (i < text.length) {
        val cp = codePointAt(text, i)
        i = when {
            cp == VS16 || isSkinTone(cp) || isTag(cp) -> i + charCount(cp)
            cp == ZWJ && i + 1 < text.length && isPictographic(codePointAt(text, i + 1)) -> i + 1 + charCount(codePointAt(text, i + 1))
            else -> return i
        }
    }
    return i
}

private fun codePointAt(text: String, i: Int): Int {
    val c = text[i]
    return if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
        ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00) + 0x10000
    } else {
        c.code
    }
}

private fun charCount(cp: Int): Int = if (cp >= 0x10000) 2 else 1

internal fun lastClusterStart(text: String): Int {
    val cps = codePoints(text)
    var i = 0
    var start = 0
    while (i < cps.size) {
        start = i
        val cp = cps[i]
        i = when {
            isKeycapBase(cp) && i + 1 < cps.size && (cps[i + 1] == KEYCAP || cps[i + 1] == VS16) -> {
                var j = i + 1
                if (j < cps.size && cps[j] == VS16) j++
                if (j < cps.size && cps[j] == KEYCAP) j + 1 else i + 1
            }

            isRegional(cp) -> if (i + 1 < cps.size && isRegional(cps[i + 1])) i + 2 else i + 1

            isPictographic(cp) -> afterCluster(cps, i + 1)

            else -> i + 1
        }
    }
    return cps.take(start).sumOf { if (it > 0xFFFF) 2 else 1 }
}

/**
 * The code points of [text], a surrogate pair read as one. The emoji panel's ⌫ also reads the
 * text before the caret through this.
 */
internal fun codePoints(text: String): IntArray {
    codePointDecodes++
    val out = ArrayList<Int>(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            out += ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00) + 0x10000
            i += 2
        } else {
            out += c.code
            i++
        }
    }
    return out.toIntArray()
}

private fun isWhitespace(cp: Int) = cp == 0x20 || cp == 0x0A || cp == 0x0D || cp == 0x09 || cp == 0xA0

private fun isKeycapBase(cp: Int) = cp in 0x30..0x39 || cp == 0x23 || cp == 0x2A

private fun isRegional(cp: Int) = cp in 0x1F1E6..0x1F1FF

private fun isSkinTone(cp: Int) = cp in 0x1F3FB..0x1F3FF

private fun isTag(cp: Int) = cp in 0xE0020..0xE007F

internal fun isPictographic(cp: Int): Boolean = cp in 0x1F000..0x1FAFF ||
    cp in 0x2600..0x27BF ||
    cp in 0x2300..0x23FF ||
    cp in 0x2B00..0x2BFF ||
    cp in LOOSE_PICTOGRAPHS ||
    cp in 0x2194..0x2199 ||
    cp in 0x21A9..0x21AA

private val LOOSE_PICTOGRAPHS = setOf(0x00A9, 0x00AE, 0x203C, 0x2049, 0x2122, 0x2139, 0x3030, 0x303D, 0x3297, 0x3299)

private const val VS16 = 0xFE0F
private const val ZWJ = 0x200D
private const val KEYCAP = 0x20E3
private const val MAX_JUMBO = 3
