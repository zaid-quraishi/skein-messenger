package chat.skein.format

/**
 * `location.pathname`'s half of a URL — everything after the authority, without the query or
 * the fragment — or `null` when the string is not an absolute URL at all.
 */
internal fun linkPath(url: String): String? {
    val scheme = url.indexOf("://")
    if (scheme < 0) return null
    val afterAuthority = url.substring(scheme + SCHEME_SEPARATOR)
    val slash = afterAuthority.indexOf('/')
    if (slash < 0) return null
    return afterAuthority.substring(slash).substringBefore('?').substringBefore('#')
}

/** The length of `://`. Named so the arithmetic above reads as "past the separator". */
private const val SCHEME_SEPARATOR = 3
