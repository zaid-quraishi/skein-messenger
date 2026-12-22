package chat.skein.data

/** Client-side pre-flight for the two fields an admin can set on a group. */
object GroupTitle {
    const val MAX_CODE_POINTS: Int = 120

    /** @return the error to show, or null when the value is worth sending. */
    fun validate(raw: String): String? {
        val trimmed = raw.trim()
        // Zero-width characters are visible to no one and are the standard way to make an
        // "empty" name that the naive check accepts. The server rejects them explicitly, so
        // accepting them here would only produce a 422 the user cannot explain.
        if (trimmed.isEmpty() || trimmed.all { it.isWhitespace() || it in ZERO_WIDTH }) return "Enter a group name"
        if (trimmed.any { it == '\n' || it == '\r' }) return "A group name cannot contain line breaks"
        if (trimmed.codePointLength() > MAX_CODE_POINTS) return "A group name is at most $MAX_CODE_POINTS characters"
        return null
    }

    /**
     * What to send: trimmed, exactly as the server will trim it. Never truncated — an
     * over-length title is [validate]'s problem and is refused, not silently shortened.
     */
    fun normalise(raw: String): String = raw.trim()

    // U+200B zero WIDTH SPACE, U+200C/U+200D the zero-width joiners, U+FEFF the BOM.
    private val ZERO_WIDTH = setOf('\u200B', '\u200C', '\u200D', '\uFEFF')
}

/** The group avatar reference. */
object GroupAvatar {
    const val MAX_LENGTH: Int = 2048

    /**
     *  @return the error to show, or null. A blank field means "no avatar", never an error.
     */
    fun validate(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return "Enter a full image URL starting with https://"
        if (trimmed.length > MAX_LENGTH) return "That URL is too long"
        return null
    }

    /** Blank clears the avatar, which the server models as an explicit null. */
    fun normalise(raw: String): String? = raw.trim().ifEmpty { null }
}

/**
 * Unicode code points, counting a surrogate pair as one. Kotlin's common stdlib has no
 * `codePointCount`, and the naive `length` is what makes an emoji cost two.
 */
internal fun String.codePointLength(): Int {
    var count = 0
    var i = 0
    while (i < length) {
        val isPair = this[i].isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()
        i += if (isPair) 2 else 1
        count++
    }
    return count
}
