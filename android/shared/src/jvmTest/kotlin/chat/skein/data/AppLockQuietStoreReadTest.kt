package chat.skein.data

import chat.skein.AppContainer
import chat.skein.db.SkeinDb
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The store-read property `AndroidNotifier.postFor`/`postLocked` and
 * `SkeinMessagingService.postLinkNotification` all rest on — [ChatLockStoreReadTest]'s exact
 * shape and reason, restated for the duress flag: a wake path never runs `boot()`, so
 * [AppLockRepository.isQuietInStore] reading the store directly, rather than an in-memory
 * mirror that has never been loaded, is the only correct choice. There is no in-memory mirror
 * to compare against here — `al_quiet` has none, deliberately (unlike `chatLock.locked` vs
 * `isLockedInStore`) — so this instead proves the read survives exactly the woken-process
 * shape: a fresh [AppContainer] whose store already carries the key.
 */
class AppLockQuietStoreReadTest {

    @Test
    fun `a woken process with no boot still reads the quiet flag from the store`() = runTest {
        val container = AppContainer(TestPlatform())

        assertFalse(container.appLock.isQuietInStore(), "not quiet by default")

        // What an earlier, decoy-entered process left behind — written the way
        // `AppLockRepository.enter(Decoy)` writes it, with no `boot()` in between.
        container.session.put(SyncKeys.AL_QUIET, "1")

        assertTrue(container.appLock.isQuietInStore(), "a fresh process — no boot, no in-memory state — must still see it")

        container.session.remove(SyncKeys.AL_QUIET)

        assertFalse(container.appLock.isQuietInStore(), "and stops being quiet once the flag is cleared, as a real unlock clears it")
    }

    @Test
    fun `enter writes al_quiet for Decoy and removes it for Real, independent of how the slot was reached`() = runTest {
        val platform = TestPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        val appLock =
            AppLockRepository(session, platform.appLockHasher, platform.appLockBiometric, platform.monotonicClock, platform.appLockMarker)

        appLock.enter(AppLockSlot.Decoy)
        assertTrue(appLock.isQuietInStore(), "a decoy entry — by PIN or by finger, this function does not know which — must set al_quiet")

        appLock.enter(AppLockSlot.Real)
        assertFalse(appLock.isQuietInStore(), "and a real entry clears it, restoring ordinary posting")
        assertNull(
            session.get(SyncKeys.AL_QUIET),
            "removed outright, not merely set to a falsy value — isQuietInStore's own contract is presence, not truthiness",
        )
    }
}
