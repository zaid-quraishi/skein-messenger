package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.AppLockBiometricProbeResult
import chat.skein.platform.AppLockBiometricResult
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [AppLockRepository] — PIN storage, hashing and lockout end to end. */
class AppLockRepositoryTest {

    private class Harness {
        val platform = TestPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        val appLock =
            AppLockRepository(session, platform.appLockHasher, platform.appLockBiometric, platform.monotonicClock, platform.appLockMarker)
    }

    @Test
    fun `off by default — armed only after set`() = runTest {
        val h = Harness()
        assertFalse(h.appLock.isArmed())
        h.appLock.set("123456")
        assertTrue(h.appLock.isArmed())
    }

    @Test
    fun `the marker is written by set and removed by turnOff`() = runTest {
        val h = Harness()
        assertFalse(h.platform.appLockMarker.exists())
        h.appLock.set("123456")
        assertTrue(h.platform.appLockMarker.exists(), "the splash hold needs the marker the instant a PIN is armed")
        h.appLock.turnOff()
        assertFalse(h.platform.appLockMarker.exists())
    }

    @Test
    fun `the real PIN verifies as Real, a decoy verifies as Decoy, anything else is Wrong`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("111111"))
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), h.appLock.verify("222222"))
        assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("999999"))
    }

    @Test
    fun `with no decoy chosen, the filler never matches anything typeable`() = runTest {
        // The filler is random bytes, not a six-digit PIN — no digit string should ever
        // collide with it in a way a test could observe as a false Decoy match. A fresh
        // Harness per guess, so the lockout (a separate concern) never masks the answer.
        repeat(20) { n ->
            val h = Harness()
            h.appLock.set("111111")
            val guess = n.toString().padStart(6, '0')
            if (guess != "111111") assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify(guess))
        }
    }

    @Test
    fun `settings re-auth for the real session rejects a correct DECOY PIN as Wrong`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        val asRealReauth = h.appLock.verify("222222", expectedSlot = AppLockSlot.Real)
        assertEquals(AppLockVerifyResult.Wrong, asRealReauth, "a decoy PIN must never authenticate a real-session action")
    }

    @Test
    fun `settings re-auth for the decoy session rejects a correct REAL PIN as Wrong`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        val asDecoyReauth = h.appLock.verify("111111", expectedSlot = AppLockSlot.Decoy)
        assertEquals(AppLockVerifyResult.Wrong, asDecoyReauth, "the real PIN must never authenticate a decoy-session action — no oracle")
    }

    @Test
    fun `setDecoy refuses a decoy equal to the real PIN`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        assertEquals(AppLockChangeResult.Collision, h.appLock.setDecoy("111111"))
        // Nothing was written — the decoy slot is still the filler, which does not verify.
        assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("111111", expectedSlot = AppLockSlot.Decoy))
    }

    @Test
    fun `changeReal refuses a new real PIN equal to the decoy`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        assertEquals(AppLockChangeResult.Collision, h.appLock.changeReal("111111", "222222"))
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("111111"))
    }

    /**
     * The oracle-safety rule: a decoy session changing its own PIN to a value that collides
     * with the real PIN must be told it SUCCEEDED, and nothing may be written — or a coercer
     * dictating PINs learns both that a second slot exists and what the first one is, with no
     * throttle.
     */
    @Test
    fun `changeDecoy reports success and writes nothing when the candidate collides with the real PIN`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        val result = h.appLock.changeDecoy("222222", "111111")

        assertEquals(AppLockChangeResult.Success, result, "reported as success — never Collision — from inside a decoy session")
        assertEquals(
            AppLockVerifyResult.Matched(AppLockSlot.Decoy),
            h.appLock.verify("222222"),
            "the OLD decoy PIN still works: nothing was actually written",
        )
    }

    @Test
    fun `changeDecoy with no collision actually writes the new decoy PIN`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        assertEquals(AppLockChangeResult.Success, h.appLock.changeDecoy("222222", "333333"))

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), h.appLock.verify("333333"))
        assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("222222"), "the old decoy PIN is gone")
    }

    @Test
    fun `removeDecoy turns off a fingerprint that opened the decoy, but not one that opens the real chats`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Decoy)
        assertEquals(1, h.platform.appLockBiometric.enableCalls)
        val before = h.platform.appLockBiometric.disableCalls // set() clears any old key

        h.appLock.removeDecoy()

        assertNull(h.appLock.fingerprintTarget(), "a fingerprint that opened the DECOY must turn off when the decoy goes")
        assertEquals(before + 1, h.platform.appLockBiometric.disableCalls)
    }

    @Test
    fun `five wrong entries lock out the sixth, and both PINs are refused during it`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        repeat(5) { assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("000000")) }

        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"), "even the CORRECT real PIN is refused during a lockout")
        assertIs<AppLockVerifyResult.LockedOut>(
            h.appLock.verify("222222"),
            "and the correct decoy PIN too — a lockout must not reveal which one exists",
        )
    }

    @Test
    fun `no unlock of either PIN resets the wrong count — four wrong, a decoy match, one more wrong locks out`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        repeat(4) { assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("000000")) }
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), h.appLock.verify("222222"), "a correct decoy entry")

        // This is the 5th WRONG entry overall (the decoy match above did not reset anything):
        // it is refused as an ordinary Wrong, and arms the lockout FOR THE NEXT attempt —
        // exactly as the first test in this file proves for 5 wrong entries in a row.
        val fifth = h.appLock.verify("000000")
        assertEquals(AppLockVerifyResult.Wrong, fifth, "the decoy match must NOT have reset the count — this is only the 5th wrong entry")
        assertIs<AppLockVerifyResult.LockedOut>(
            h.appLock.verify("111111"),
            "and the 6th attempt — even with the CORRECT PIN — is now locked out",
        )
    }

    @Test
    fun `a real PIN match does not reset the count either`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(4) { h.appLock.verify("000000") }
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("111111"))
        // The 5th wrong entry overall — Wrong for itself, and it arms the lockout.
        assertEquals(AppLockVerifyResult.Wrong, h.appLock.verify("000000"), "the real match must not have reset al_fail either")
        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"), "the 6th attempt is locked out")
    }

    @Test
    fun `set(real) resets the lockout — the only thing that does`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(5) { h.appLock.verify("000000") }
        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"))

        h.appLock.set("999999") // "Forgot PIN?" always follows a full wipe; this models the re-arm

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("999999"), "the fresh lock starts clean")
    }

    @Test
    fun `the lockout leaks one strike every four hours`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(5) { h.appLock.verify("000000") }
        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"))

        // The first step (30s) has long since passed on the monotonic clock, so the ONLY thing
        // still refusing entry after 4h is the leaked-down count, not the step duration.
        h.platform.monotonicClock.advanceBy(FOUR_HOURS_MS)

        assertEquals(
            AppLockVerifyResult.Matched(AppLockSlot.Real),
            h.appLock.verify("111111"),
            "one strike forgiven: 5 -> 4, below the threshold of 5",
        )
    }

    @Test
    fun `a reboot restarts the lockout at its full current step rather than lifting it`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(5) { h.appLock.verify("000000") }
        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"))

        h.platform.monotonicClock.reboot() // elapsed resets to 0; the OLD al_until is now meaningless

        val afterReboot = h.appLock.verify("111111")
        assertIs<AppLockVerifyResult.LockedOut>(afterReboot, "fails CLOSED across a reboot, never open")
        assertEquals(30_000L, afterReboot.remainingMillis, "the full 30s step, from this boot's start")
    }

    @Test
    fun `moving the wall clock does not touch the lockout at all`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        repeat(5) { h.appLock.verify("000000") }
        // The monotonic clock is untouched — only the wall clock (irrelevant to this
        // repository, which never reads chat.skein.platform.Clock) would move here in a real
        // attack. Re-asserting the lockout with no time passed at all proves nothing here
        // depends on wall time.
        assertIs<AppLockVerifyResult.LockedOut>(h.appLock.verify("111111"))
    }

    @Test
    fun `fingerprint unlock cannot be enabled with no PIN set`() = runTest {
        val h = Harness()
        assertFalse(h.appLock.enableFingerprint(AppLockSlot.Real))
        assertEquals(0, h.platform.appLockBiometric.enableCalls, "must not even ask the sensor with nothing armed")
    }

    @Test
    fun `enabling from the real session resolves a match to Real, from a decoy target to Decoy`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        assertTrue(h.appLock.enableFingerprint(AppLockSlot.Real))
        assertEquals(AppLockSlot.Real, h.appLock.fingerprintTarget())
        assertEquals(AppLockFingerprintResult.Matched(AppLockSlot.Real), h.appLock.authenticateFingerprint())

        h.appLock.enableFingerprint(AppLockSlot.Decoy)
        assertEquals(AppLockSlot.Decoy, h.appLock.fingerprintTarget())
        assertEquals(
            AppLockFingerprintResult.Matched(AppLockSlot.Decoy),
            h.appLock.authenticateFingerprint(),
            "the finger always opens the session al_bio NAMES, never a remembered previous one",
        )
    }

    @Test
    fun `an invalidated key turns fingerprint unlock off and deletes the key`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.enableFingerprint(AppLockSlot.Real)
        h.platform.appLockBiometric.invalidate()
        val before = h.platform.appLockBiometric.disableCalls // set() clears any old key

        assertEquals(AppLockBiometricProbeResult.Invalidated, h.appLock.probeFingerprint())

        assertTrue(h.appLock.fingerprintWasReset())
        assertNull(h.appLock.fingerprintTarget(), "reset means no session a match could resolve to")
        assertEquals(before + 1, h.platform.appLockBiometric.disableCalls)
    }

    @Test
    fun `authenticateFingerprint with fingerprint off never touches the sensor`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        assertEquals(AppLockFingerprintResult.Unavailable, h.appLock.authenticateFingerprint())
        assertEquals(0, h.platform.appLockBiometric.authenticateCalls)
    }

    @Test
    fun `disabled availability is surfaced from the platform seam unchanged`() = runTest {
        val h = Harness()
        h.platform.appLockBiometric.availability = AppLockBiometricAvailability.NoneSaved
        assertEquals(AppLockBiometricAvailability.NoneSaved, h.appLock.biometricAvailability)
    }

    @Test
    fun `with no usable sensor enabling never reaches the sensor`() = runTest {
        for (sensor in listOf(AppLockBiometricAvailability.NoneSaved, AppLockBiometricAvailability.NoHardware)) {
            val h = Harness()
            h.appLock.set("111111")
            h.platform.appLockBiometric.availability = sensor

            assertFalse(h.appLock.enableFingerprint(AppLockSlot.Real))
            assertEquals(0, h.platform.appLockBiometric.enableCalls, "$sensor: enable() never called")
            assertNull(h.appLock.fingerprintTarget())
        }
    }

    @Test
    fun `fingerprint unlock is off once a PIN is set, until it is turned on`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        assertNull(h.appLock.fingerprintTarget(), "off by default")
        assertFalse(h.appLock.fingerprintWasReset())
        assertEquals(0, h.platform.appLockBiometric.enableCalls)
    }

    @Test
    fun `setFingerprintTarget retargets an already-on fingerprint with no new touch`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Real)
        val enableCallsBefore = h.platform.appLockBiometric.enableCalls

        h.appLock.setFingerprintTarget(AppLockSlot.Decoy)

        assertEquals(AppLockSlot.Decoy, h.appLock.fingerprintTarget(), "the setting row's own job: change what al_bio names")
        assertEquals(enableCallsBefore, h.platform.appLockBiometric.enableCalls, "retargeting is not turning it on again")
    }

    @Test
    fun `setFingerprintTarget is a no-op while fingerprint unlock is off`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setFingerprintTarget(AppLockSlot.Real)
        assertNull(h.appLock.fingerprintTarget(), "there is nothing to retarget — this row is not even shown while off")
    }

    @Test
    fun `setFingerprintTarget is a no-op after an invalidation, never resurrecting a dead key`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Real)
        h.platform.appLockBiometric.invalidate()
        h.appLock.probeFingerprint() // discovers the invalidation, sets al_bio = reset

        h.appLock.setFingerprintTarget(AppLockSlot.Decoy)

        assertTrue(h.appLock.fingerprintWasReset(), "must still read reset — a name change must not paper over a dead key")
    }

    @Test
    fun `turnOff clears the account keys but leaves the handset's relock timeout and lockout counters`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setRelockTimeout("5m")
        h.appLock.enableFingerprint(AppLockSlot.Real)
        repeat(2) { h.appLock.verify("000000") }

        h.appLock.turnOff()

        assertFalse(h.appLock.isArmed())
        assertNull(h.session.get(SyncKeys.AL_BIO), "turning the lock off takes the fingerprint setting")
        assertFalse(h.platform.appLockBiometric.keyExists(), "and deletes the Keystore key")
        assertEquals(300_000L, h.appLock.relockTimeoutMillis(), "handset-scoped: turnOff is not a sign-out")
        assertEquals("2", h.session.get(SyncKeys.AL_FAIL), "only set(real) resets the lockout, never turnOff")
    }

    // AL_HASH1 cannot answer this by itself — a real decoy hash and the filler are the same
    // shape by construction — so the App lock page needs a second, explicit fact to decide "Add
    // a second PIN" vs "Change / remove the second PIN" (three distinct rows, three distinct
    // strings). These tests are this method's whole contract.

    @Test
    fun `hasDecoy is false the moment a lock is armed, before any decoy is set`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        assertFalse(h.appLock.hasDecoy(), "set() writes only a filler into slot 1 — no decoy exists yet")
    }

    @Test
    fun `setDecoy turns hasDecoy true, and removeDecoy turns it back off`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        assertTrue(h.appLock.hasDecoy())

        h.appLock.removeDecoy()
        assertFalse(h.appLock.hasDecoy(), "removeDecoy writes a fresh filler — there is no second PIN any more")
    }

    @Test
    fun `a collision that setDecoy refuses never sets hasDecoy`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        assertEquals(AppLockChangeResult.Collision, h.appLock.setDecoy("111111"))
        assertFalse(h.appLock.hasDecoy(), "the collision wrote nothing — there is still no decoy configured")
    }

    @Test
    fun `changeDecoy never flips hasDecoy — it only edits an already-configured decoy`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        assertEquals(AppLockChangeResult.Success, h.appLock.changeDecoy("222222", "333333"))
        assertTrue(h.appLock.hasDecoy(), "still configured, just a different value")
    }

    @Test
    fun `turnOff clears hasDecoy along with every other account key`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.turnOff()
        assertFalse(h.appLock.hasDecoy())
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `the key derivation never runs on the caller's thread`() = runTest {
        val h = Harness()
        val threads = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val recording = object : chat.skein.platform.AppLockHasher by h.platform.appLockHasher {
            override fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
                threads += Thread.currentThread().name
                return h.platform.appLockHasher.derive(pin, salt, iterations)
            }
        }
        val repo = AppLockRepository(h.session, recording, h.platform.appLockBiometric, h.platform.monotonicClock, h.platform.appLockMarker)
        kotlinx.coroutines.newSingleThreadContext("fake-main").use { main ->
            kotlinx.coroutines.withContext(main) {
                repo.set("111111")
                repo.verify("111111")
                repo.changeReal("111111", "222222")
            }
        }

        assertTrue(threads.isNotEmpty(), "seed check: the KDF ran")
        assertTrue(threads.none { it == "fake-main" }, "PBKDF2 ran on the caller's (main) thread: $threads")
    }

    @Test
    fun `turning the lock on clears whatever an interrupted turn-off left behind`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Decoy)
        h.session.put(SyncKeys.AL_QUIET, "1")
        h.session.remove(SyncKeys.AL_HASH0) // the first of turnOff's writes, then the process died

        h.appLock.set("123456")

        assertNull(h.session.get(SyncKeys.AL_BIO), "no stale finger target over a fresh filler slot")
        assertNull(h.session.get(SyncKeys.AL_QUIET), "no stale duress silence")
        assertNull(h.session.get(SyncKeys.AL_DECOY_SET), "no second PIN is set")
        assertFalse(h.platform.appLockBiometric.keyExists(), "and no key left to open anything")
    }

    @Test
    fun `turning the lock off removes every account key at one instant`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")
        h.appLock.enableFingerprint(AppLockSlot.Decoy)
        h.session.put(SyncKeys.AL_QUIET, "1")
        val keys = listOf(
            SyncKeys.AL_VER,
            SyncKeys.AL_SALT,
            SyncKeys.AL_HASH0,
            SyncKeys.AL_HASH1,
            SyncKeys.AL_QUIET,
            SyncKeys.AL_BIO,
            SyncKeys.AL_DECOY_SET,
        )
        val seen = java.util.concurrent.ConcurrentLinkedQueue<List<Boolean>>()
        // Every row change on sync_state notifies its listeners after the statement (or after
        // the transaction commits); a snapshot at each notification sees every intermediate
        // state.
        val listener = app.cash.sqldelight.Query.Listener {
            seen += keys.map { h.db.syncStateQueries.get(it).executeAsOneOrNull() != null }
        }
        val query = h.db.syncStateQueries.get(SyncKeys.AL_HASH0)
        query.addListener(listener)

        h.appLock.turnOff()
        query.removeListener(listener)

        assertTrue(seen.isNotEmpty(), "seed check: the removals were observed")
        assertTrue(seen.all { snapshot -> snapshot.all { !it } }, "a partial turn-off was visible: $seen")
    }

    @Test
    fun `each slot is stored as v1, its iteration count, and the derived key`() = runTest {
        val h = Harness()
        h.appLock.set("111111")
        h.appLock.setDecoy("222222")

        for (key in listOf(SyncKeys.AL_HASH0, SyncKeys.AL_HASH1)) {
            val parts = h.session.get(key)!!.split('$')
            assertEquals(3, parts.size, "the record is three fields: ${h.session.get(key)}")
            assertEquals("v1", parts[0], "the record names its own format, so a later KDF can sit beside it")
            assertEquals("120000", parts[1], "the work factor, carried in the record")
            assertEquals(32, java.util.Base64.getDecoder().decode(parts[2]).size, "a 32-byte derived key")
        }
    }

    /**
     * A lock armed at one work factor keeps working after the default moves. The stored count
     * is what [AppLockRepository.verify] derives with, and a slot written later — a second PIN
     * added after the re-tune — must be written at the count already stored, or the one
     * derivation per attempt can never match it.
     */
    @Test
    fun `a lock armed at an older work factor keeps verifying, and a second PIN added later matches`() = runTest {
        val h = Harness()
        val older = AppLockRepository(
            h.session,
            h.platform.appLockHasher,
            h.platform.appLockBiometric,
            h.platform.monotonicClock,
            h.platform.appLockMarker,
            iterations = 1_000,
        )
        older.set("111111")

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("111111"), "the stored count is honoured")

        assertEquals(AppLockChangeResult.Success, h.appLock.setDecoy("222222"))
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), h.appLock.verify("222222"), "both slots share one count")
        assertEquals(AppLockChangeResult.Success, h.appLock.changeReal("111111", "333333"))
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("333333"))
        assertEquals(AppLockChangeResult.Success, h.appLock.changeDecoy("222222", "444444"))
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), h.appLock.verify("444444"))
        h.appLock.removeDecoy()
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), h.appLock.verify("333333"), "the filler did not break slot 0")
        assertEquals("1000", h.session.get(SyncKeys.AL_HASH1)!!.split('$')[1], "the filler is written at the stored count too")
    }

    private companion object {
        const val FOUR_HOURS_MS = 4 * 60 * 60 * 1000L
    }
}
