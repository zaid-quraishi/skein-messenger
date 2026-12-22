package chat.skein.platform

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Owns the "foreground conversation" marker by token, not by conversation id. */
@OptIn(ExperimentalAtomicApi::class)
class ForegroundConversationHolder {
    private class Entry(val token: Any, val conversationId: String?)

    private val current = AtomicReference<Entry?>(null)

    /** Marks [conversationId] foreground and returns the token that owns this claim. */
    fun enter(conversationId: String?): Any {
        val token = Any()
        current.store(Entry(token, conversationId))
        return token
    }

    /** Clears the marker, but only while [token] is still the current owner. */
    fun leave(token: Any) {
        val existing = current.load()
        if (existing != null && existing.token === token) {
            current.compareAndSet(existing, null)
        }
    }

    /** The conversation currently marked foreground, or null. */
    val value: String?
        get() = current.load()?.conversationId
}
