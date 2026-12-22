package chat.skein.data

import chat.skein.platform.DeviceAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Which conversations are locked on this handset, and the one question that lets anyone past
 * them.
 *
 * There is no endpoint, no column, no frame and no delta field. A lock is a statement about the
 * phone in your hand — the borrowed-phone threat is the only one it addresses — so the set
 * lives in one `sync_state` key ([SyncKeys.CHAT_LOCKED_CIDS], a CSV) and is cleared with the
 * session, since the ids it names belong to one account.
 */
class ChatLockRepository(private val session: SessionStore, private val deviceAuth: DeviceAuth) {
    private val _locked = MutableStateFlow<Set<String>>(emptySet())

    /**
     * One change to the set at a time. [load] runs after the screens are already up and
     * suspends between reading the store and publishing what it read, so a chat locked in that
     * window was put back in the ordinary list by the older set.
     */
    private val change = Mutex()

    /** The locked ids, for the chat list to subtract and the locked surface to filter by. */
    val locked: StateFlow<Set<String>> = _locked.asStateFlow()

    /**
     * Whether this device can authenticate at all — the affordance renders disabled when not.
     */
    val available: Boolean get() = deviceAuth.available

    /** Read at boot, before the first chat-list composition. */
    suspend fun load(stillExists: (suspend (Set<String>) -> Set<String>)? = null) = change.withLock {
        val stored = parse(session.get(SyncKeys.CHAT_LOCKED_CIDS))
        val live = if (stillExists == null || stored.isEmpty()) stored else stillExists(stored)

        _locked.value = live

        if (live != stored) persist(live)
    }

    fun isLocked(conversationId: String): Boolean = conversationId in _locked.value

    /**
     * The same question asked of the STORE, for callers that cannot assume [load] has run —
     * today the notifier, whose commonest caller is an FCM wake in a process that loaded the
     * session and nothing else.
     *
     * [locked] is empty until `AppContainer.boot()` fills it, and an empty set read by the
     * notifier means *print the sender and the message*, so the flow is the one source it must
     * not use. [setLocked] commits the row before it returns, so the store answers this
     * question wherever the flow could — and in the woken process, where the flow cannot.
     */
    suspend fun isLockedInStore(conversationId: String): Boolean = conversationId in parse(session.get(SyncKeys.CHAT_LOCKED_CIDS))

    /**
     * Prove, then set. Returns false when the user did not authenticate, in which case nothing
     * changed — the caller renders no error, because a dismissal is a choice rather than a
     * failure.
     */
    suspend fun setLocked(conversationId: String, locked: Boolean): Boolean {
        if (!authenticate()) return false

        change.withLock {
            val next = if (locked) _locked.value + conversationId else _locked.value - conversationId
            _locked.value = next
            persist(next)
        }

        return true
    }

    /** Absent, never empty: `SessionStore.remove`'s own rule about the two being different. */
    private suspend fun persist(ids: Set<String>) {
        if (ids.isEmpty()) {
            session.remove(SyncKeys.CHAT_LOCKED_CIDS)
        } else {
            session.put(SyncKeys.CHAT_LOCKED_CIDS, ids.sorted().joinToString(","))
        }
    }

    /**
     * Forget the locked set held in memory, WITHOUT touching the stored one.
     *
     * Called when the session ends: `SessionStore.clear()` removes the key, but this object
     * outlives it inside the container, so a stale set would otherwise keep hiding the NEXT
     * account's conversations by coincidence of id.
     */
    fun forget() {
        _locked.value = emptySet()
    }

    /** The prompt in flight, if any — what [cancelPrompt] cancels. */
    @Volatile
    private var prompt: Job? = null

    /** The gate in front of the locked surface. */
    suspend fun authenticate(): Boolean = coroutineScope {
        val attempt = async { deviceAuth.authenticate() }
        prompt = attempt
        try {
            attempt.await()
        } catch (cancelled: CancellationException) {
            ensureActive() // the caller itself was cancelled: that is not ours to swallow
            false
        } finally {
            if (prompt === attempt) prompt = null
        }
    }

    /** Cancels an in-flight [authenticate], which then answers `false`. */
    fun cancelPrompt() {
        prompt?.cancel()
    }

    private fun parse(raw: String?): Set<String> = raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
}
