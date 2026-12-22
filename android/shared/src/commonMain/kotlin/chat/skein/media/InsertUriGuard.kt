package chat.skein.media

/**
 * The confused-deputy guard on [chat.skein.platform.MediaPlatform.claim]: a keyboard, clipboard
 * or drag source hands over a `Uri` it chose, and this app opens it under its own identity — a
 * `content://` grant this app already holds, or a `file://` path it can read outright. Without
 * this check, a hostile IME or clip source could name one of this app's own non-exported
 * `FileProvider` paths (`content://<applicationId>.media/{media,outbox,export}/...`) and have
 * this app read and send another conversation's cached media, or a `file://` URI reaching
 * outside any provider at all — the standard confused-deputy shape for a received content URI.
 *
 * @param uri The item's URI, exactly as [chat.skein.platform.InsertedItem.uri] carries it.
 * @param ownAuthorities This app's own content-provider authorities (its `FileProvider`
 *  authority, at minimum) — a URI naming one of these is refused, whatever its scheme.
 */
fun insertUriAllowed(uri: String, ownAuthorities: Set<String>): Boolean {
    val schemeEnd = uri.indexOf("://")
    if (schemeEnd < 0) return false
    val scheme = uri.substring(0, schemeEnd)
    if (!scheme.equals("content", ignoreCase = true)) return false // no file://, no anything else
    val afterScheme = uri.substring(schemeEnd + 3)
    val raw = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if ('%' in raw) return false
    val user = raw.substringBeforeLast('@', missingDelimiterValue = "")
    if ('@' in raw && (user.isEmpty() || !user.all { it.isDigit() })) return false
    val authority = raw.substringAfterLast('@')
    return authority.isNotEmpty() && ownAuthorities.none { it.equals(authority, ignoreCase = true) }
}
