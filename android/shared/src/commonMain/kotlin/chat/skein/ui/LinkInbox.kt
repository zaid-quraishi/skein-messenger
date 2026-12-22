package chat.skein.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One link this process has been handed and has not acted on yet.
 *
 * Every link surface on Android publishes from `MainActivity.onCreate`, and every consumer of
 * one is a `LaunchedEffect` inside the composition. Those two do not overlap on a cold start.
 * `setContent` only schedules a composition — the `ComposeView`'s composition is created when
 * the view is attached to the window, which is after `onCreate` has returned — so at the moment
 * `handleDeepLink(intent)` runs there is no collector in the process.
 */
class LinkInbox<T : Any> {

    private val _pending = MutableStateFlow<T?>(null)

    /** The link waiting to be acted on, or `null` when there is none. */
    val pending: StateFlow<T?> = _pending.asStateFlow()

    /** Hand a link over. Safe before anything is collecting — that is the whole point. */
    fun offer(value: T) {
        _pending.value = value
    }

    /**
     * Called by the reader the instant it has acted, so the link is delivered exactly once and
     * a rotation does not replay a navigation the user has already left.
     */
    fun clear() {
        _pending.value = null
    }

    /**
     * Take the pending link only if there is a session to act on it with, clearing it in the
     * same breath — or answer `null` and leave it waiting.
     *
     * Taking and clearing are one decision and they were two statements.
     */
    fun claim(sessionExists: Boolean): T? {
        if (!sessionExists) return null
        val value = _pending.value ?: return null
        clear()
        return value
    }
}
