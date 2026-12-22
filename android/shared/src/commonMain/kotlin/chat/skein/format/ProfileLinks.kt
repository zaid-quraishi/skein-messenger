package chat.skein.format

/**
 * The one shape a handle travels in, and the one expression that decides what a handle is.
 *
 * Four call sites in this client have to agree on the same two sentences — this is the link and
 * this is a handle: the Profile sheet that BUILDS the link and its QR, the deep-link resolver
 * that opens one (`chat.skein.android.DeepLinks`), the scanner that decides whether a decoded
 * QR is a profile or a pairing payload, and the preview screen that looks the handle up. Three
 * of those are Android-module code and one is `commonMain`, so "the same regex, written out
 * four times" would drift silently in exactly the way that produces a link one surface accepts
 * and another ignores.
 */
object ProfileLinks {

    /**
     * `{web_url}/app/u/{username}` — the profile link, and the exact string a profile QR
     * encodes.
     *
     * An `https` URL and not a `skein://` one, and that is the whole decision: a QR held up
     * across a table is read by whatever camera app the other person has, so a payload only an
     * installed Skein could act on would be a QR that does nothing for the people it exists
     * for. A phone that does have the app opens the same URL as an App Link instead.
     */
    fun link(webUrl: String, username: String): String = "${webUrl.trimEnd('/')}$WEB_PATH$username"

    /**
     * The `users` CHECK, on this side of the wire. See the class docblock for why it is
     * copied.
     */
    fun isUsername(candidate: String): Boolean = USERNAME.matches(candidate) && !candidate.contains("__")

    /**
     * The handle inside a profile link, or `null` for anything that is not one.
     *
     * Accepts the two shapes a link can arrive in — `{web_url}/app/u/{h}` from a scan, a paste
     * or a browser, and `skein://u/{h}` from inside the app — and nothing else. In particular
     * it does not accept a bare `handle` or `@handle`, and that omission is the point rather
     * than an oversight: this function's hardest caller is the QR scanner, where the
     * alternative meaning of a decoded string is a pairing code. `ABCD1234` satisfies the
     * username expression perfectly, so a lenient parser here would classify a linking QR as a
     * profile and quietly break device pairing. A link says it is a link.
     */
    fun usernameFromLink(raw: String): String? {
        val trimmed = raw.trim()
        val handle = when {
            // The app scheme first, because its authority IS the path (`skein://u/asha` has no
            // host), so reading it with `linkPath` would look for `/app/u/` under `/asha` and
            // find nothing. The query and the fragment are still cut — that is what `linkPath`
            // does for the other arm, and what keeps `skein://u/asha?utm=x` one answer on both
            // clients.
            trimmed.startsWith(APP_SCHEME_PATH, ignoreCase = true) ->
                trimmed.drop(APP_SCHEME_PATH.length).substringBefore('?').substringBefore('#')

            // Only the two schemes this client itself builds. "Any scheme, then look at the
            // path" would lift a handle out of `ftp://…/app/u/asha`, and that leniency is how
            // a pairing URL ends up being read for its path.
            trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> {
                val path = linkPath(trimmed) ?: return null
                // Case-sensitive, because a path is: `/APP/U/asha` is refused on both clients.
                if (!path.startsWith(WEB_PATH)) return null
                path.substring(WEB_PATH.length)
            }

            else -> return null
        }
        return handle.takeIf(::isUsername)
    }

    /**
     * The web path both clients mount the preview at. Shared so the two spellings cannot
     * drift.
     */
    const val WEB_PATH: String = "/app/u/"

    /** The in-app fallback that works on a handset whose App Link verification never ran. */
    const val APP_SCHEME_PATH: String = "skein://u/"

    private val USERNAME = Regex("^[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9]$")
}
