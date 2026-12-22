package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.JvmPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What signing out takes, and what it deliberately leaves behind.
 *
 * `sync_state` holds two different kinds of thing under one flat key space, and
 * [SessionStore.clear] is the only place the difference is visible. Some keys name the ACCOUNT
 * — the credential, the delta cursor, the set of conversations that account locked — and a
 * sign-out must take them, or the next person to sign in on this handset inherits a fact about
 * somebody else. The rest are statements about this HANDSET, made by the person holding it,
 * true of no account at all: the notification pause, the wallpaper, and now
 * [SyncKeys.FORCE_RELAY_CALLS].
 */
class SessionStoreClearTest {

    // The real [LocalStore] rather than a stub, because `endSession()` below drives the wipe
    // for real; `clear()` never reaches it. Its media purge is a no-op here — `JvmPlatform`
    // has no media stack, which is exactly the failure `LocalStore.purgeMedia` swallows.
    private fun store(): SessionStore {
        val platform = JvmPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        return SessionStore(db, write, LocalStore(db, write, platform.media))
    }

    @Test
    fun `signing out takes the account's keys and leaves this handset's own`() = runTest {
        val session = store()
        session.save(token = "t", userId = "7", deviceId = "d1")
        session.put(SyncKeys.CHAT_LOCKED_CIDS, "c1,c2")
        session.put(SyncKeys.LAST_SYNC_AT, "1780000000001")
        session.put(SyncKeys.NOTIFICATIONS_PAUSED_UNTIL, "1780000000000")
        session.put(SyncKeys.FORCE_RELAY_CALLS, "1")
        session.put(SyncKeys.WELCOME_SEEN_VERSION, "1")

        session.clear()

        assertNull(session.get(SyncKeys.AUTH_TOKEN), "the credential is what clear() is FOR")
        assertNull(
            session.get(SyncKeys.CHAT_LOCKED_CIDS),
            "account-scoped: those conversations were locked by the account that just left",
        )
        assertNull(
            session.get(SyncKeys.LAST_SYNC_AT),
            "account-scoped: it is the instant the ACCOUNT last converged, and `onForegrounded` skips a sync while it is fresh",
        )
        assertEquals(
            "1780000000000",
            session.get(SyncKeys.NOTIFICATIONS_PAUSED_UNTIL),
            "device-scoped: the pause is a statement about this handset being quiet, not about a login",
        )
        assertEquals(
            "1",
            session.get(SyncKeys.FORCE_RELAY_CALLS),
            "device-scoped, and clearing it would be the fail-OPEN direction — see this class's docblock",
        )
        assertEquals(
            "1",
            session.get(SyncKeys.WELCOME_SEEN_VERSION),
            "device-scoped: three screens somebody already read are not un-read by a sign-out",
        )
    }

    /** The introduction outlives a departure. */
    @Test
    fun `the introduction survives a departure`() = runTest {
        val session = store()
        session.save(token = "t", userId = "7", deviceId = "d1")
        session.put(SyncKeys.WELCOME_SEEN_VERSION, "1")

        session.endSession()

        assertEquals(
            "1",
            session.get(SyncKeys.WELCOME_SEEN_VERSION),
            "a handset that has introduced itself has introduced itself; the force-relay " +
                "key is the precedent, and this is the same kind of fact",
        )
    }

    /** The third kind of key, and the reason it needed one. */
    @Test
    fun `the store's owner outlives a cleared credential and dies with the rows`() = runTest {
        val session = store()
        session.save(token = "t", userId = "7", deviceId = "d1")

        session.clear()

        assertEquals(
            "7",
            session.get(SyncKeys.STORE_OWNER_ID),
            "a 401 leaves account 7's rows in place, so something has to still say they are 7's",
        )

        session.endSession()

        assertNull(session.get(SyncKeys.STORE_OWNER_ID), "the label goes with the rows it labels")
    }

    /**
     * The app-lock keys are a fourth kind, and they sort with the credential, not with the
     * device facts. A PIN set on this account must survive exactly what the messages it guards
     * survive — kept by [SessionStore.clear] (a `401` leaves the rows readable, so the lock
     * that guards them must still be there), gone with them in [SessionStore.endSession].
     * [SyncKeys.AL_AFTER] is the control case: sorted into the wrong half, this falsifies by
     * leaving [SyncKeys.AL_HASH0] behind after a sign-out or wiping [SyncKeys.AL_AFTER] on a
     * mere `401`.
     */
    @Test
    fun `an app lock survives a 401 and is gone after a sign-out — the handset timeout outlives both`() = runTest {
        val session = store()
        session.save(token = "t", userId = "7", deviceId = "d1")
        session.put(SyncKeys.AL_VER, "1")
        session.put(SyncKeys.AL_SALT, "c2FsdA==")
        session.put(SyncKeys.AL_HASH0, "120000\$aGFzaDA=")
        session.put(SyncKeys.AL_HASH1, "120000\$aGFzaDE=")
        session.put(SyncKeys.AL_QUIET, "1")
        session.put(SyncKeys.AL_BIO, "real")
        session.put(SyncKeys.AL_DECOY_SET, "1")
        session.put(SyncKeys.AL_AFTER, "1m")
        session.put(SyncKeys.AL_FAIL, "3")
        session.put(SyncKeys.AL_FAIL_AT, "1:500")
        session.put(SyncKeys.AL_UNTIL, "1:900")

        session.clear()

        assertEquals("1", session.get(SyncKeys.AL_VER), "account-scoped: kept by clear(), like the messages it guards")
        assertEquals("c2FsdA==", session.get(SyncKeys.AL_SALT), "the shared salt survives a 401 with the hashes")
        assertEquals("120000\$aGFzaDA=", session.get(SyncKeys.AL_HASH0), "a 401 must not silently drop an armed lock")
        assertEquals("120000\$aGFzaDE=", session.get(SyncKeys.AL_HASH1), "the decoy/filler slot survives with slot 0")
        assertEquals("1", session.get(SyncKeys.AL_QUIET), "the duress flag names the same account, kept the same way")
        assertEquals("real", session.get(SyncKeys.AL_BIO), "which session a finger opens is an account fact too")
        assertEquals("1", session.get(SyncKeys.AL_DECOY_SET), "whether a second PIN is configured goes with the slots it describes")
        assertEquals("1m", session.get(SyncKeys.AL_AFTER), "handset-scoped: a relock cadence is a fact about this phone")
        assertEquals("3", session.get(SyncKeys.AL_FAIL), "handset-scoped: a 401 must not be a way to clear the lockout count")
        assertEquals("1:500", session.get(SyncKeys.AL_FAIL_AT))
        assertEquals("1:900", session.get(SyncKeys.AL_UNTIL), "nor a way to end a lockout")

        session.endSession()

        assertNull(session.get(SyncKeys.AL_VER), "the lock goes with the rows it guards")
        assertNull(session.get(SyncKeys.AL_SALT))
        assertNull(session.get(SyncKeys.AL_HASH0))
        assertNull(session.get(SyncKeys.AL_HASH1))
        assertNull(session.get(SyncKeys.AL_QUIET), "nothing left to be quiet about once the account is wiped")
        assertNull(session.get(SyncKeys.AL_BIO))
        assertNull(session.get(SyncKeys.AL_DECOY_SET))
        assertEquals("1m", session.get(SyncKeys.AL_AFTER), "the handset's own cadence outlives the account entirely")
        assertEquals("3", session.get(SyncKeys.AL_FAIL), "only a new real PIN resets the count, never a sign-out")
        assertEquals("1:500", session.get(SyncKeys.AL_FAIL_AT))
        assertEquals("1:900", session.get(SyncKeys.AL_UNTIL))
    }

    /**
     * `endSession()` calls the biometric seam's `disable()` and removes the splash marker,
     * after the hashes are gone. Falsified by an implementation that fires [SessionStore]'s
     * `onSessionEnded` hook before the wipe transaction, or not at all.
     */
    @Test
    fun `ending a session disables the biometric key and clears the marker after the wipe`() = runTest {
        var calls = 0
        var hashPresentWhenCalled = true
        val platform = JvmPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val local = LocalStore(db, write, platform.media)
        val session = SessionStore(
            db,
            write,
            local,
            onSessionEnded = {
                calls += 1
                hashPresentWhenCalled = db.syncStateQueries.get(SyncKeys.AL_HASH0).executeAsOneOrNull() != null
            },
        )
        session.save(token = "t", userId = "7", deviceId = "d1")
        session.put(SyncKeys.AL_HASH0, "120000\$aGFzaDA=")

        session.clear()
        assertEquals(0, calls, "a 401 keeps the lock, so it keeps the fingerprint key and the splash marker too")
        session.save(token = "t2", userId = "7", deviceId = "d1")

        session.endSession()

        assertEquals(1, calls, "called exactly once by endSession()")
        assertEquals(false, hashPresentWhenCalled, "the marker/key hook must see the hashes already gone")
    }
}
