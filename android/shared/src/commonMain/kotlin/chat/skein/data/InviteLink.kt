package chat.skein.data

import chat.skein.format.linkPath

/* A group's invite, in both directions. */

/** The one path an invite link has, on either client. */
private const val JOIN_PATH = "/app/join/"

/**
 * The code's own alphabet: base64url of sixteen random bytes, which the server mints as
 * twenty-two characters.
 *
 * The `{8,}` floor is a shape check and not a length rule — the server is the authority on
 * whether a code exists — and it is what stops a URL that merely happens to sit under
 * `/app/join/` from passing a stray fragment off as a code. The same expression fences the
 * browser's boot-time parser, so a link either client builds is a link either client reads.
 */
private val INVITE_CODE = Regex("[A-Za-z0-9_-]{8,}")

/**
 * Whether [candidate] is code-SHAPED, for the caller that already holds the code on its own.
 *
 * The component half of [inviteCodeFrom] — see the file header for why there are two doors —
 * and the ONLY way to ask that question outside this file. A `Boolean` rather than the regex
 * itself, so the expression stays private and cannot be re-anchored, widened, or matched with
 * `containsMatchIn` somewhere else.
 */
fun isInviteCode(candidate: String): Boolean = INVITE_CODE.matches(candidate)

/**
 * What to show, copy and share for [code] — or the bare code when [webUrl] is unknown.
 *
 * A null [webUrl] is `GET /config` having failed, or a server too old to send the field. The
 * code on its own is a worse link and a perfectly good fallback: it still joins, because the
 * paste field on both clients takes a bare code as readily as a URL. Failing the section
 * instead would cost an admin the one thing they came for.
 */
fun inviteLinkFor(webUrl: String?, code: String): String =
    if (webUrl.isNullOrBlank()) code else webUrl.trim().trimEnd('/') + JOIN_PATH + code

/**
 * The code inside a pasted invite link, or the input trimmed when it is not one.
 *
 * Never null and never an error: "this is not a link I recognise" and "this is already a bare
 * code" are the same answer to the caller, which is to send it and let the server say whether
 * it names a group. See the file header for why the match is exact.
 */
fun inviteCodeFrom(raw: String): String {
    val trimmed = raw.trim()
    // `location.pathname`'s half of the URL — everything after the authority, without the
    // query or the fragment — because that is precisely what the browser's parser matches
    // against, and two parsers that disagree about where a path ends would disagree about
    // links.
    val path = linkPath(trimmed) ?: return trimmed
    if (!path.startsWith(JOIN_PATH)) return trimmed
    val code = path.removePrefix(JOIN_PATH)
    return if (isInviteCode(code)) code else trimmed
}
