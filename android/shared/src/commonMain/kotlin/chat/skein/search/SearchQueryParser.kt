package chat.skein.search

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus

/**
 * The one grammar: `from:`, `in:`, `before:`, `after:`, `has:link`, and bare terms AND-ed as
 * prefixes with order irrelevant.
 *
 * No query is ever refused for its grammar. An operator prefix is a guess about intent, made on
 * a string the user is still typing, so every way of being wrong degrades towards running the
 * query rather than towards an error the user cannot act on.
 */
object SearchQueryParser {

    /** The five keywords. Text before a colon that is not one of these is not an operator. */
    private val KEYWORDS = setOf("from", "in", "before", "after", "has")

    /**
     * @param chosen  value → id, for pickers the user has settled.
     * @param dismissed values whose picker the user dismissed; each degrades to a bare term.
     */
    @Suppress("CyclomaticComplexMethod")
    fun parse(
        raw: String,
        users: SearchResolver = SearchResolver { SearchResolution.None },
        conversations: SearchResolver = SearchResolver { SearchResolution.None },
        zone: TimeZone = TimeZone.currentSystemDefault(),
        chosen: Map<String, String> = emptyMap(),
        dismissed: Set<String> = emptySet(),
    ): ParsedSearch {
        val terms = mutableListOf<String>()
        val pickers = mutableListOf<SearchPicker>()
        var fromUserId: String? = null
        var conversationId: String? = null
        var beforeMs: Long? = null
        var afterMs: Long? = null
        var hasLink = false

        for (token in raw.split(WHITESPACE).filter(String::isNotEmpty)) {
            val colon = token.indexOf(':')
            val keyword = if (colon > 0) token.substring(0, colon).lowercase().takeIf { it in KEYWORDS } else null
            val value = if (keyword == null) "" else token.substring(colon + 1)

            when {
                // Text whose colon does not follow one of the five keywords is not an operator
                // at all: searched exactly as typed, colon and all.
                keyword == null -> terms += token

                // A known keyword carrying no value contributes no operator and no term.
                value.isEmpty() -> Unit

                keyword == "has" -> if (value.equals("link", ignoreCase = true)) hasLink = true else terms += value

                keyword == "before" || keyword == "after" -> {
                    val day = parseDay(value, zone)
                    when {
                        day == null -> terms += value
                        keyword == "before" -> beforeMs = day.startOfDay
                        else -> afterMs = day.endOfDayExclusive
                    }
                }

                else -> {
                    val resolver = if (keyword == "from") users else conversations
                    // See `settle`: null = a picker is outstanding, so contribute nothing at
                    // all; "" = unresolvable or dismissed, so degrade to the VALUE as a bare
                    // term; anything else is the resolved id.
                    when (val id = settle(keyword, value, resolver, chosen, dismissed, pickers)) {
                        null -> Unit
                        "" -> terms += value
                        else -> if (keyword == "from") fromUserId = id else conversationId = id
                    }
                }
            }
        }

        return ParsedSearch(
            query = SearchQuery(
                terms = terms.map { it.take(SearchLimits.TERM_MAX_CHARS) }
                    .filter { it.isNotEmpty() }
                    .take(SearchLimits.MAX_TERMS),
                fromUserId = fromUserId,
                conversationId = conversationId,
                beforeMs = beforeMs,
                afterMs = afterMs,
                hasLink = hasLink,
            ),
            pickers = pickers,
        )
    }

    /**
     * Returns the resolved id, `""` to mean "degrade this value to a term", or `null` to mean
     * "a picker is outstanding, contribute nothing". The user's own choice is honoured before
     * the resolver is consulted, so settling a picker cannot be undone by the resolver
     * changing under it.
     */
    private fun settle(
        keyword: String,
        value: String,
        resolver: SearchResolver,
        chosen: Map<String, String>,
        dismissed: Set<String>,
        pickers: MutableList<SearchPicker>,
    ): String? {
        chosen[value]?.let { return it }
        if (value in dismissed) return ""
        return when (val resolution = resolver.resolve(value)) {
            is SearchResolution.One -> resolution.id

            SearchResolution.None -> ""

            is SearchResolution.Many -> {
                pickers += SearchPicker(keyword, value, resolution.candidates)
                null
            }
        }
    }

    /**
     * `YYYY-MM-DD` resolved to absolute instants on the device, in the device's own time zone —
     * which is what keeps time zones off the server entirely: the endpoint compares instants
     * and holds no notion of a user's day.
     *
     * Both bounds are exclusive of the named day. `before:D` is strictly before the start of D;
     * `after:D` is strictly after the end of D. So `after:X before:Y` names the open interval
     * between them, and the client hands the server bounds it has already made exclusive —
     * which is why the SQL can compare `created_at >= :after` and `< :before` without a second
     * opinion about what a day is.
     */
    private fun parseDay(value: String, zone: TimeZone): DayBounds? {
        val date = runCatching { LocalDate.parse(value) }.getOrNull() ?: return null
        return DayBounds(
            startOfDay = date.atStartOfDayIn(zone).toEpochMilliseconds(),
            endOfDayExclusive = date.plus(DatePeriod(days = 1)).atStartOfDayIn(zone).toEpochMilliseconds(),
        )
    }

    private data class DayBounds(val startOfDay: Long, val endOfDayExclusive: Long)

    private val WHITESPACE = Regex("\\s+")
}
