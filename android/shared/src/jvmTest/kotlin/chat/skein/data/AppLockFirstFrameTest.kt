package chat.skein.data

import chat.skein.LockState
import chat.skein.Route
import chat.skein.db.SkeinDb
import chat.skein.platform.AppLockMarker
import chat.skein.platform.TestPlatform
import chat.skein.ui.lockCoverShown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppLockFirstFrameTest {

    private val platform = TestPlatform()
    private val db = SkeinDb(platform.sqlDriver())
    private val write = TransactionRunner(db, Dispatchers.Unconfined)

    private fun hashesPresent(): Boolean = db.syncStateQueries.get(SyncKeys.AL_HASH0).executeAsOneOrNull() != null ||
        db.syncStateQueries.get(SyncKeys.AL_HASH1).executeAsOneOrNull() != null

    /**
     * Records, at each marker write and removal, whether a hash row existed at that instant.
     */
    private inner class CheckingMarker : AppLockMarker {
        var present = false
        val hashesAtWrite = mutableListOf<Boolean>()
        val hashesAtRemove = mutableListOf<Boolean>()

        override fun exists() = present

        override fun write() {
            hashesAtWrite += hashesPresent()
            present = true
        }

        override fun remove() {
            hashesAtRemove += hashesPresent()
            present = false
        }
    }

    private val marker = CheckingMarker()
    private val session = SessionStore(db, write, LocalStore(db, write, platform.media), onSessionEnded = { marker.remove() })
    private val appLock = AppLockRepository(session, platform.appLockHasher, platform.appLockBiometric, platform.monotonicClock, marker)

    @Test
    fun `set writes the marker before the first hash`() = runTest {
        appLock.set("111111")

        assertEquals(listOf(false), marker.hashesAtWrite, "no hash may exist without the marker already written")
        assertTrue(marker.present)
    }

    @Test
    fun `turnOff removes the marker after the last hash`() = runTest {
        appLock.set("111111")
        appLock.setDecoy("222222")

        appLock.turnOff()

        assertEquals(listOf(false), marker.hashesAtRemove, "the marker may only go once no hash is left to guard")
    }

    @Test
    fun `ending the session removes the marker after the wipe took the hashes`() = runTest {
        session.save(token = "t", userId = "u1", deviceId = "d1")
        appLock.set("111111")

        session.endSession()

        assertEquals(listOf(false), marker.hashesAtRemove)
    }

    @Test
    fun `the host is covered for an armed install until boot decides, and for the lock screen`() {
        assertTrue(lockCoverShown(Route.Loading, LockState.Off, root = null, armedHint = true))
        assertTrue(lockCoverShown(Route.Locked, LockState.Locked, root = null, armedHint = false))
    }
}
