package chat.skein.platform

/**
 * Posts and clears notifications. Implemented in `:androidApp`; the spine only ever calls it,
 * and it reads only the local database — never a push payload.
 */
interface Notifier {
    suspend fun postFor(conversationId: String)

    /**
     * Cancels these conversations' notifications and settles the group summary once for the
     * whole batch: a delta page clears every read chat on it, and one summary update per chat
     * could trip the platform's enqueue rate. A summary re-post is a post, so it goes through
     * the app-lock quiet gate; a clear while quiet only cancels.
     */
    suspend fun clear(conversationIds: Collection<String>)

    /**
     * Cancels every notification this app has posted.
     *
     * Called from every path that ends a session — sign-out, a device revocation, account
     * deletion, a `401` — because none of those paths otherwise touches what is already sitting
     * in the shade or on the lock screen. Without it, `MessagingStyle` notifications naming a
     * sender and quoting a message body stay visible on a handset whose owner has just declared
     * it lost, signed out of, or deleted the account on.
     */
    fun clearAll()

    /** Suppression input: a conversation open in the foreground posts nothing. */
    fun enterConversation(conversationId: String): Any

    /** Clears the foreground marker, but only while [token] still owns it. */
    fun leaveConversation(token: Any)

    /**
     * Hands the user to the platform's own per-channel settings.
     *
     * The whole of the sound/importance/vibration/DND surface is the operating system's: it
     * already stores those per device and already shows them in a UI the user knows, so a
     * second in-app copy would be a second answer to the same question and one of the two would
     * be wrong. What the application owes is the route — a user who looks for these controls
     * here must find them rather than be told to look elsewhere.
     */
    fun openChannelSettings() = Unit

    /**
     * Customises one conversation: mints its channel if it has none, seeded from the category
     * channel's current importance, and hands the user straight to the platform's settings for
     * it.
     */
    fun openConversationChannelSettings(conversationId: String, type: String) = Unit

    /**
     * Removes a conversation's own channel where membership ends.
     *
     * This is not a reset, and the difference is observable. The platform restores a deleted
     * channel's settings when a channel with the same identifier is created again — so
     * rejoining a conversation and customising it again recovers the earlier tone rather than
     * starting from the default. That is the defined outcome and not a surprise: the user chose
     * that sound, nothing here discarded it, and a rejoined group playing an old sound is to be
     * understood rather than reported.
     */
    fun deleteConversationChannel(conversationId: String) = Unit

    object NoOp : Notifier {
        override suspend fun postFor(conversationId: String) = Unit

        override suspend fun clear(conversationIds: Collection<String>) = Unit

        override fun clearAll() = Unit

        override fun enterConversation(conversationId: String): Any = Unit

        override fun leaveConversation(token: Any) = Unit
    }
}

/** One conversation's notification: [Notifier.clear] with a batch of one. */
suspend fun Notifier.clear(conversationId: String) = clear(listOf(conversationId))
