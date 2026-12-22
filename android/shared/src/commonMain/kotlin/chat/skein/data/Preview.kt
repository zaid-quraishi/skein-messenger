package chat.skein.data

/**
 * The chat-list preview, computed locally for a pending message so the row updates the instant
 * the user hits send. The server recomputes its own authoritative copy; this is only ever a
 * placeholder until the metadata delta lands.
 */
object Preview {
    private const val MAX_CHARS = 120

    /** U+0001, matching the server's `Preview::MARKER` byte for byte. */
    private val MARKER: String = Char(1).toString()

    /**
     * The chat-list preview for a message carrying an attachment, computed locally so the row
     * updates the instant the user hits send.
     *
     * Byte-identical to the server's `Preview::forKind($kind, $caption)`: the kind's marker,
     * then a single space, then the caption where one was sent. That grammar is the server's
     * and is reproduced rather than invented — a reader takes the token up to the first space
     * as the marker and everything after it as the caption — so this placeholder and the
     * authoritative value that replaces it a round trip later are the same string, and the
     * chat-list row does not visibly rewrite itself.
     */
    fun marker(kind: String, caption: String? = null, animated: Boolean = false, borderless: Boolean = false): String? {
        val effectiveKind = when {
            borderless -> "sticker"
            animated -> "gif"
            else -> kind
        }
        return of(if (caption.isNullOrEmpty()) MARKER + effectiveKind else "$MARKER$effectiveKind $caption")
    }

    /**
     * The preview of a message as the server writes it, for the paths that apply a message
     * from the server, the socket's `msg.new` and the sync batch: the same rule as
     * `SendMessage.php`'s. A deleted message is `deleted`; one with an attachment is its
     * [marker] (borderless → `sticker`, animated → `gif`, else the kind) with the caption; the
     * bodyless structured types are their type's marker; anything else is its text. Building
     * it from the body alone wrote NULL for a voice note or an uncaptioned GIF, and the
     * chat-list row went empty.
     */
    fun forMessage(
        type: String,
        body: String?,
        attachmentKind: String?,
        animated: Boolean = false,
        borderless: Boolean = false,
        deleted: Boolean = false,
    ): String? = when {
        deleted -> MARKER + DELETED
        attachmentKind != null -> marker(attachmentKind, body, animated, borderless)
        type in BODYLESS_TYPES -> marker(type)
        else -> of(body)
    }

    private const val DELETED = "deleted"

    /** The structured types with no body, which the server marks with their own name. */
    private val BODYLESS_TYPES = setOf("contact", "location", "sticker")

    fun of(body: String?): String? {
        if (body == null) return null
        val collapsed = body.replace(Regex("[\\r\\n]+"), " ").trim()
        if (collapsed.length <= MAX_CHARS) return collapsed
        // Truncate on a code-point boundary so no partial surrogate pair is produced.
        var end = MAX_CHARS
        if (collapsed[end - 1].isHighSurrogate()) end -= 1
        return collapsed.substring(0, end)
    }
}
