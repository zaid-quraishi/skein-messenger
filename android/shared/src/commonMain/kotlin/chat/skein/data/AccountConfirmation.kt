package chat.skein.data

/**
 * Whether a typed confirmation names the account: trimmed, with one leading `@` removed,
 * compared case-insensitively — the server's own rule, reproduced here so the confirm button
 * gates on the identical test rather than a looser or stricter guess at it.
 *
 * This function decides only whether the button is enabled.
 */
internal fun matchesAccountConfirmation(typed: String, username: String): Boolean {
    if (username.isBlank()) return false
    val normalized = typed.trim().removePrefix("@")
    return normalized.equals(username, ignoreCase = true)
}
