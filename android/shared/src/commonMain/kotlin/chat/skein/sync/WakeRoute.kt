package chat.skein.sync

/**
 * Which path an FCM data wake takes, decided here so a JVM test can prove a read wake never
 * reaches the message path, which is the one that posts.
 *
 * - `{"t":"r","read_cid":…}` — a read somewhere else: refresh and clear, never post.
 * - `{"t":"m","cid":…}` — a message; an older server sent no `t`, so a bare `cid` is one too.
 * - `{"t":"l"}` — a device was linked to the account.
 * - anything else, including an unknown `t`, is ignored rather than guessed at.
 */
sealed interface WakeRoute {
    data class Message(val conversationId: String) : WakeRoute

    data class Read(val conversationId: String) : WakeRoute

    data object Link : WakeRoute

    data object Ignore : WakeRoute

    companion object {
        fun of(data: Map<String, String>): WakeRoute = when (data["t"]) {
            "r" -> data["read_cid"]?.let(::Read) ?: Ignore
            "l" -> Link
            null, "m" -> data["cid"]?.let(::Message) ?: Ignore
            else -> Ignore
        }
    }
}
