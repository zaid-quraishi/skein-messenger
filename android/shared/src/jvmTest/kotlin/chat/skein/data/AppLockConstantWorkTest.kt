package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.AppLockHasher
import chat.skein.platform.JvmAppLockHasher
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AppLockConstantWorkTest {

    private class CountingHasher(private val real: AppLockHasher = JvmAppLockHasher()) : AppLockHasher {
        var deriveCalls = 0
            private set
        var constantTimeEqualsCalls = 0
            private set

        override fun newSalt(): ByteArray = real.newSalt()
        override fun randomBytes(count: Int): ByteArray = real.randomBytes(count)

        override fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
            deriveCalls += 1
            return real.derive(pin, salt, iterations)
        }

        override fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
            constantTimeEqualsCalls += 1
            return real.constantTimeEquals(a, b)
        }

        fun reset() {
            deriveCalls = 0
            constantTimeEqualsCalls = 0
        }
    }

    private class Harness {
        val platform = TestPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        val hasher = CountingHasher()
        val appLock = AppLockRepository(session, hasher, platform.appLockBiometric, platform.monotonicClock, platform.appLockMarker)
    }

    @Test
    fun `a real match derives once and compares twice, never short-circuiting on the first match`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.hasher.reset()

        h.appLock.verify("111111")

        assertEquals(1, h.hasher.deriveCalls, "exactly one KDF run per attempt")
        assertEquals(2, h.hasher.constantTimeEqualsCalls, "BOTH slots compared, even though the first one already matched")
    }

    @Test
    fun `a decoy match costs the identical amount of work as a real match`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.hasher.reset()

        h.appLock.verify("222222")

        assertEquals(1, h.hasher.deriveCalls)
        assertEquals(2, h.hasher.constantTimeEqualsCalls)
    }

    @Test
    fun `a wrong entry costs the identical amount of work too`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.hasher.reset()

        h.appLock.verify("999999")

        assertEquals(1, h.hasher.deriveCalls)
        assertEquals(2, h.hasher.constantTimeEqualsCalls)
    }

    @Test
    fun `with no decoy chosen, a wrong entry against the filler still costs the identical work`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        // No setDecoy() at all — slot 1 holds only the unguessable filler.
        h.hasher.reset()

        h.appLock.verify("999999")

        assertEquals(1, h.hasher.deriveCalls)
        assertEquals(
            2,
            h.hasher.constantTimeEqualsCalls,
            "the filler slot is still compared, indistinguishable from a real decoy at the storage layer",
        )
    }

    @Test
    fun `neither finger path ever runs the KDF at all`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Real)
        h.hasher.reset()

        h.appLock.authenticateFingerprint()
        h.appLock.probeFingerprint()

        assertEquals(0, h.hasher.deriveCalls, "zero KDF runs on either finger path")
        assertEquals(0, h.hasher.constantTimeEqualsCalls)
    }

    @Test
    fun `a locked-out attempt runs no KDF and no compare at all`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(5) { h.appLock.verify("000000") }
        h.hasher.reset()

        h.appLock.verify("111111") // the correct PIN, refused purely by the lockout

        assertEquals(0, h.hasher.deriveCalls, "the lockout must refuse before any hashing, even of the CORRECT PIN")
        assertEquals(0, h.hasher.constantTimeEqualsCalls)
    }

    @Test
    fun `a decoy-session change that collides with the real PIN costs the same work as one that does not`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        h.hasher.reset()
        h.appLock.changeDecoy("222222", "333333") // written
        val written = h.hasher.deriveCalls to h.hasher.constantTimeEqualsCalls

        h.hasher.reset()
        h.appLock.changeDecoy("333333", "111111") // collides with the real PIN: reported, not written
        val collided = h.hasher.deriveCalls to h.hasher.constantTimeEqualsCalls

        assertEquals(written, collided, "(derives, compares) must match on both branches")
    }
}
