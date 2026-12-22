package chat.skein.search

/**
 * The one thing either executor ever receives.
 *
 * Both engines get a struct; neither ever sees user text it has to interpret. The server's
 * endpoint takes structured parameters only (`text`, `from_user_id`, `conversation_id`,
 * `before`, `after`, `has_link`) and holds no grammar at all: a `text` value containing
 * `from:someone` is matched as text, because there is nothing on that side that could read it
 * as an operator.
 */
data class SearchQuery(
    /**
     * Bare tokens, AND-ed, each matched as a word PREFIX. Never empty for a runnable query.
     */
    val terms: List<String> = emptyList(),
    /** `from:` — resolved locally to a user id. */
    val fromUserId: String? = null,
    /** `in:` — resolved locally to a conversation id. */
    val conversationId: String? = null,
    /** `before:D` — strictly before the start of day D, as an instant in the DEVICE's zone. */
    val beforeMs: Long? = null,
    /** `after:D` — strictly after the end of day D, as an instant in the DEVICE's zone. */
    val afterMs: Long? = null,
    /** `has:link`. */
    val hasLink: Boolean = false,
) {
    /**
     * A query with no terms matches nothing and must not be sent: the server refuses it 422.
     */
    val isRunnable: Boolean get() = terms.isNotEmpty()
}

/**
 * Protocol bounds, enforced identically here and in `config('skein.search')` on the server, so
 * a server rejection is unreachable from a correct client rather than merely unlikely. Never
 * read from configuration on either side: these are not tuning knobs.
 *
 * A term list longer than eight is a paste, not a query — AND-ing means each extra term only
 * narrows, so the cap costs precision on inputs that were never going to match. Sixty- four
 * characters is longer than any real word in any script and short enough that a 4 KB body
 * pasted into the box cannot become one 4 KB lexeme.
 */
object SearchLimits {
    const val MAX_TERMS: Int = 8
    const val TERM_MAX_CHARS: Int = 64
}

/** One candidate a `from:`/`in:` value matched, for the picker the user settles. */
data class SearchCandidate(val id: String, val label: String)

/** What a `from:`/`in:` value resolved to against locally held rows only. */
sealed interface SearchResolution {
    /** Exactly one held record matched: it resolves without interrupting the user. */
    data class One(val id: String) : SearchResolution

    /** Several matched. The client MUST NOT guess — it presents these and the user chooses. */
    data class Many(val candidates: List<SearchCandidate>) : SearchResolution

    /** Nothing matched. The operator is dropped and its VALUE becomes a bare term. */
    data object None : SearchResolution
}

/**
 * The seam the repository fills in: given an operator's value, what does this device hold?
 * Matched case-insensitively against `user.username` / `user.display_name` for `from:` and
 * `conversation.display_title` for `in:`.
 *
 * A lambda, so the parser stays pure and synchronous and its tests need no store.
 */
fun interface SearchResolver {
    fun resolve(value: String): SearchResolution
}

/**
 * An unsettled ambiguity: the operator matched several held records and the user must pick.
 */
data class SearchPicker(
    /** `from` or `in`, lower-cased. */
    val keyword: String,
    /**
     * The value exactly as the user typed it — the key for [SearchQueryParser.parse]'s maps.
     */
    val value: String,
    val candidates: List<SearchCandidate>,
)

/**
 * A parse: the structured query, plus any pickers the UI has still to settle.
 *
 * While a picker is outstanding its operator contributes neither an id nor a term — the client
 * does not guess in either direction. The rest of the query still runs, because no query is
 * ever refused for its grammar.
 */
data class ParsedSearch(val query: SearchQuery, val pickers: List<SearchPicker> = emptyList())
