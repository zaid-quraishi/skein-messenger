package chat.skein.data

import chat.skein.db.SkeinDb
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Session(val token: String, val userId: String, val deviceId: String)

object SyncKeys {
    const val AUTH_TOKEN = "auth_token"
    const val USER_ID = "user_id"
    const val DEVICE_ID = "device_id"
    const val CONVERSATIONS_SINCE = "conversations_since"
    const val PUSH_TOKEN_SENT = "push_token_sent"
    const val PUSH_TOKEN_APP_VERSION = "push_token_app_version"
    const val LAST_SYNC_AT = "last_sync_at"

    /**
     * The build the update dialog last offered on this device: once per version, written by
     * Update and by Not now alike.
     */
    const val UPDATE_PROMPTED_BUILD = "update_prompted_build"

    /**
     * Whose copy of itself this store holds: the user id whose rows are in `skein.db` right
     * now, absent when nobody's are.
     */
    const val STORE_OWNER_ID = "store_owner_id"

    /**
     * Pause all: the instant the pause ends, epoch millis as a string, absent when not paused.
     * Never a boolean and never a boolean plus a timer — a flag needs something to clear it,
     * and nothing does after a process death, a reboot, or an app the user simply never opens
     * again; its failure mode is a phone that is silent for a week. An end instant compared
     * against `now()` at post time expires by itself with no timer to have survived.
     */
    const val NOTIFICATIONS_PAUSED_UNTIL = "notifications_paused_until"

    /**
     * The global wallpaper default: the id of a [chat.skein.ui.SkeinWallpapers] option, absent
     * when the user has chosen none. Absent is the initial state and absent means today's
     * appearance, so an installation that updates and touches nothing changes by nothing.
     *
     * Device-local by construction, in exactly [NOTIFICATIONS_PAUSED_UNTIL]'s sense:
     * `sync_state` is this handset's own key/value table, and this key has no column, no
     * endpoint, no delta field and no frame.
     */
    const val WALLPAPER_DEFAULT = "wallpaper_default"

    /**
     * Chat lock: the conversation ids locked ON this HANDSET, comma-separated, absent when none
     * are.
     *
     * Device-local in exactly [WALLPAPER_DEFAULT]'s sense — no column, no endpoint, no delta
     * field and no frame — because a lock on this phone is a fact about this phone. Two
     * handsets locking differently are simply two handsets, so there is no conflict rule to
     * write and nothing for a server to leak: the set never leaves the device.
     */
    const val CHAT_LOCKED_CIDS = "chat_locked_cids"

    /**
     * Force relay: `"1"` when every call from this handset must be routed through the TURN
     * relay, absent when it must not. Absent is the initial state and absent is off, so an
     * installation that updates and touches nothing calls exactly as it did.
     *
     * Present-or-absent rather than `"1"`/`"0"` on [SessionStore.remove]'s rule that absent and
     * empty are different values in this table: turning the setting off is the removal of a
     * fact, not the storage of a second one.
     */
    const val FORCE_RELAY_CALLS = "force_relay_calls"

    /**
     * The introduction: the version of the three value screens this INSTALLATION has been
     * shown, absent when it has been shown none. Compared against
     * [chat.skein.INTRODUCTION_VERSION] by `AppContainer.boot()`, so raising that constant
     * introduces the product once more to everybody and leaves them alone afterwards.
     *
     * A version rather than a boolean, and that is the one decision here. A boolean can only
     * answer "has this handset ever been introduced", which is the wrong question the first
     * time the screens are rewritten: there would be no way to show new ones without also
     * showing them to people who had already agreed to be shown nothing.
     */
    const val WELCOME_SEEN_VERSION = "welcome_seen_version"

    /**
     * The account's Two-step PIN as this handset last read it from the server: `"1"` armed,
     * `"0"` not, absent when it has never been read.
     */
    const val TWO_STEP_ARMED = "two_step_armed"

    // Two families, and the division is the same one this table already enforces for every
    // other key: WHOSE fact is it.

    /**
     * The record format version, account-scoped. Lets the iteration count be re-tuned later
     * with no migration.
     */
    const val AL_VER = "al_ver"

    /**
     * The one 16-byte [chat.skein.platform.AppLockHasher.newSalt] both slots share, base64,
     * account-scoped.
     */
    const val AL_SALT = "al_salt"

    /**
     * The real PIN's hash, `v1$<iter>$<b64 dk>`, account-scoped. Absent means the lock is
     * [chat.skein.data.AppLockRepository.isArmed] `false` — this is the one key that decides
     * it.
     */
    const val AL_HASH0 = "al_hash0"

    /**
     * The decoy PIN's hash, or — with no decoy set — an unguessable filler hash of random
     * bytes, account-scoped.
     */
    const val AL_HASH1 = "al_hash1"

    /**
     * The duress flag: `"1"` the instant a decoy session opens, absent otherwise,
     * account-scoped.
     */
    const val AL_QUIET = "al_quiet"

    /**
     * Which session a fingerprint match opens: absent (off), `"real"`, `"decoy"`, or `"reset"`
     * (turned off because the saved fingerprints changed underneath it). Account-scoped, like
     * the hashes it stands beside — it says which session a finger opens, and that answer must
     * go when the lock goes.
     */
    const val AL_BIO = "al_bio"

    const val AL_DECOY_SET = "al_decoy_set"

    const val AL_AFTER = "al_after"

    /**
     * The wrong-entry count since the last full reset. Handset-scoped and persisted so a
     * kill-and-retry cannot clear it; no unlock of either PIN, or a fingerprint, ever
     * decrements it — see [chat.skein.data.AppLockRepository] for why a reset-on-match would
     * be a free search of the real PIN.
     */
    const val AL_FAIL = "al_fail"

    /**
     * When [AL_FAIL] last changed, as `"<bootCount>:<elapsedRealtimeMillis>"`. Handset-scoped.
     */
    const val AL_FAIL_AT = "al_fail_at"

    /**
     * The lockout deadline, `"<bootCount>:<elapsedRealtimeMillis>"` — never wall-clock. Absent
     * when not locked out. Handset-scoped.
     */
    const val AL_UNTIL = "al_until"
}

/**
 * A typed wrapper over the `sync_state` key/value table.
 *
 * [peek] is the non-suspending in-memory mirror the Ktor `defaultRequest` block reads to attach
 * `Authorization: Bearer …` without doing IO per request. It is populated by [load] during
 * `boot()` and by [save] on a successful verify.
 */
class SessionStore(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val local: LocalStore,
    /**
     * Everything that must have stopped before the wipe transaction opens. Wired by
     * `AppContainer` to `Sender.stop()`; a no-op by default, which is what keeps every
     * existing test constructor compiling — `Sender`'s own `onUnauthenticated`, `onSeqGap` and
     * `onAccepted` are defaulted for the same reason.
     *
     * A lambda rather than a `Sender` parameter because the dependency runs the other way:
     * `Sender` takes a [SessionStore] (it clears on a `401`), so naming it here would be a
     * cycle.
     */
    private val quiesce: suspend () -> Unit = {},
    /**
     * What must happen after the wipe, not before: deleting the app-lock Keystore key and
     * removing the `app_lock_armed` marker file. Wired by `AppContainer` to `{
     * platform.appLockBiometric.disable(); platform.appLockMarker.remove() }`. A no-op default
     * for every existing test constructor, exactly [quiesce]'s reason.
     *
     * Ordered opposite to [quiesce] on purpose: [quiesce] must finish before the wipe
     * transaction opens, while the marker must be removed after the last hash is gone.
     */
    private val onSessionEnded: () -> Unit = {},
) {
    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    fun peek(): Session? = _session.value

    suspend fun load(): Session? = write.write {
        val token = rawGet(SyncKeys.AUTH_TOKEN)
        val userId = rawGet(SyncKeys.USER_ID)
        val deviceId = rawGet(SyncKeys.DEVICE_ID)
        val loaded = if (token != null && userId != null && deviceId != null) Session(token, userId, deviceId) else null
        _session.value = loaded
        loaded
    }

    suspend fun save(token: String, userId: String, deviceId: String) {
        val owner = write.write { rawGet(SyncKeys.STORE_OWNER_ID) }
        if (owner != null && owner != userId) endSession()
        write.transaction {
            db.syncStateQueries.put(SyncKeys.AUTH_TOKEN, token)
            db.syncStateQueries.put(SyncKeys.USER_ID, userId)
            db.syncStateQueries.put(SyncKeys.DEVICE_ID, deviceId)
            if (userId.isNotEmpty()) db.syncStateQueries.put(SyncKeys.STORE_OWNER_ID, userId)
        }
        _session.value = Session(token, userId, deviceId)
    }

    /**
     * Leaving: the drainer stops, the account's rows and keys go together, then its files, and
     * the `null` that tells the rest of the app goes last.
     *
     * The two callers are the two events that end one account's ownership of this handset — the
     * deliberate sign-out ([DeviceRepository.signOut]) and a different user id arriving at
     * [save]. They call the same function rather than each doing the two steps, because the
     * failure mode of "wipe, and also clear" written twice is one of them being written once.
     */
    suspend fun endSession() {
        quiesce()
        local.wipe {
            removeAccountKeys()
            removeAppLockAccountKeys()
            // The store's own label, removed here and nowhere else: `clear()` deliberately
            // keeps it so that [save] can still see whose rows these were. See the key.
            db.syncStateQueries.remove(SyncKeys.STORE_OWNER_ID)
        }
        _session.value = null
        // AFTER the transaction commits, never before — see this parameter's own docblock.
        onSessionEnded()
    }

    /**
     * Forget the credential. [endSession] is what a sign-out calls, not this.
     *
     * A `401` from anywhere lands on this function and the local message store is deliberately
     * not wiped: the user's queued and delivered history is theirs, and re-authenticating on
     * the same device should not cost them their outbox.
     */
    suspend fun clear() {
        write.transaction { removeAccountKeys() }
        _session.value = null
    }

    /**
     * The account half of the `sync_state` division, as a plain function so that both the
     * callers who need it can supply their own transaction: [clear] opens one, and
     * [endSession] folds these into the wipe's so the two cannot be torn apart by a kill.
     */
    private fun removeAccountKeys() {
        db.syncStateQueries.remove(SyncKeys.AUTH_TOKEN)
        db.syncStateQueries.remove(SyncKeys.USER_ID)
        db.syncStateQueries.remove(SyncKeys.DEVICE_ID)
        db.syncStateQueries.remove(SyncKeys.CONVERSATIONS_SINCE)
        db.syncStateQueries.remove(SyncKeys.PUSH_TOKEN_SENT)
        // Account-scoped, unlike the pause and the wallpaper: see the key's own docblock for
        // why signing out must take the locks with it.
        db.syncStateQueries.remove(SyncKeys.CHAT_LOCKED_CIDS)
        db.syncStateQueries.remove(SyncKeys.LAST_SYNC_AT)
        // The account's Two-step PIN as last read: the next account's is its own.
        db.syncStateQueries.remove(SyncKeys.TWO_STEP_ARMED)
    }

    /**
     * The app-lock half of [removeAccountKeys], deliberately a separate function: these six are
     * kept by [clear] — [removeAccountKeys] runs there too, and folding these in would remove a
     * still-valid lock the instant a `401` arrived, silently, while the messages it guards
     * stayed fully readable. Called only from [endSession], where the rows themselves are
     * going.
     */
    private fun removeAppLockAccountKeys() {
        db.syncStateQueries.remove(SyncKeys.AL_VER)
        db.syncStateQueries.remove(SyncKeys.AL_SALT)
        db.syncStateQueries.remove(SyncKeys.AL_HASH0)
        db.syncStateQueries.remove(SyncKeys.AL_HASH1)
        db.syncStateQueries.remove(SyncKeys.AL_QUIET)
        db.syncStateQueries.remove(SyncKeys.AL_BIO)
        db.syncStateQueries.remove(SyncKeys.AL_DECOY_SET)
    }

    suspend fun get(key: String): String? = write.write { rawGet(key) }

    suspend fun put(key: String, value: String) = write.write { db.syncStateQueries.put(key, value) }

    /**
     * Removes a key, which for a cursor is not the same as writing an empty one. `SyncEngine`
     * passes `CONVERSATIONS_SINCE` straight through to `api.conversationDelta`, whose
     * `since?.let { parameter(…) }` treats `""` as a value and sends `?since=` — a malformed
     * timestamp the server refuses. Absent is what "start from the beginning" is spelled as on
     * this wire, and only a removal produces it.
     */
    suspend fun remove(key: String) = write.write { db.syncStateQueries.remove(key) }

    /**
     * Several keys written and removed in one transaction, so no reader — and no crash — ever
     * sees half of the change.
     */
    suspend fun edit(put: Map<String, String> = emptyMap(), remove: Collection<String> = emptyList()) = write.transaction {
        remove.forEach { db.syncStateQueries.remove(it) }
        put.forEach { (key, value) -> db.syncStateQueries.put(key, value) }
    }

    private fun rawGet(key: String): String? = db.syncStateQueries.get(key).executeAsOneOrNull()
}
