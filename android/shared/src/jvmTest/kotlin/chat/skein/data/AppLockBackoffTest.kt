package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AppLockBackoffTest {

    private class Harness {
        val platform = TestPlatform()
        val db = SkeinDb(platform.sqlDriver())
        val write = TransactionRunner(db, Dispatchers.Unconfined)
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))

        fun appLock() =
            AppLockRepository(session, platform.appLockHasher, platform.appLockBiometric, platform.monotonicClock, platform.appLockMarker)
    }

    @Test
    fun `a fingerprint match during a PIN lockout succeeds and leaves the lockout exactly as it was`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        appLock.enableFingerprint(AppLockSlot.Real)
        repeat(5) { appLock.verify("000000") }
        val before = assertIs<AppLockVerifyResult.LockedOut>(appLock.verify("111111"), "seed check: actually locked out")

        val fingerprint = appLock.authenticateFingerprint()

        assertEquals(AppLockFingerprintResult.Matched(AppLockSlot.Real), fingerprint, "the finger is not subject to the PIN lockout at all")
        val after =
            assertIs<AppLockVerifyResult.LockedOut>(appLock.verify("111111"), "the PIN lockout must be untouched by the finger match")
        assertTrue(
            after.remainingMillis <= before.remainingMillis,
            "no time travel — merely unchanged or a little less as the clock advanced",
        )
        assertEquals(h.session.get(SyncKeys.AL_FAIL), "5", "al_fail must not have moved")
    }

    /**
     * "Survives a simulated process restart" — a fresh [AppLockRepository] instance over the
     * SAME [SessionStore]/db, exactly as a real process death and relaunch would leave it,
     * with no in-memory state carried over (this class holds none, by construction — every
     * read is a store read — but this is the test that actually proves it rather than assuming
     * it from the absence of a field).
     */
    @Test
    fun `the lockout survives a simulated process restart`() = runTest {
        val h = Harness()
        val firstProcess = h.appLock()
        firstProcess.set("111111")
        repeat(5) { firstProcess.verify("000000") }
        assertIs<AppLockVerifyResult.LockedOut>(firstProcess.verify("111111"))

        // A brand-new AppLockRepository over the identical session/db — nothing about the
        // FIRST instance is reused.
        val secondProcess = h.appLock()

        assertIs<AppLockVerifyResult.LockedOut>(
            secondProcess.verify("111111"),
            "a fresh instance over the same store must see the same lockout — it is not an in-memory fact",
        )
    }

    @Test
    fun `repeated correct decoy entries, on their own, never approach the lockout`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        appLock.setDecoy("222222")

        repeat(50) { assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), appLock.verify("222222")) }

        assertEquals(null, h.session.get(SyncKeys.AL_FAIL), "fifty correct decoy entries must never have written a single strike")
    }

    @Test
    fun `twenty wrong entries never wipe the PIN — only a lockout, never data loss`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")

        repeat(20) {
            appLock.verify("000000")
            // Past the longest lockout step (30 min, capped) every time, so every one of the
            // 20 calls is a genuine new wrong attempt rather than one swallowed by an
            // already-active lockout (which would return LockedOut without recording
            // anything).
            h.platform.monotonicClock.advanceBy(MAX_LOCKOUT_STEP_MS + 1_000L)
        }

        assertTrue(appLock.isArmed(), "twenty wrong entries must not have wiped the armed PIN")
        assertEquals(
            AppLockVerifyResult.Matched(AppLockSlot.Real),
            appLock.verify("111111"),
            "the real PIN itself must still be exactly what it was",
        )
    }

    /**
     * The leaky bucket's own long-run shape: one wrong entry every 12 hours, with a real
     * unlock between each pair, over 5 days. Each wrong entry is forgiven (12h > 4h) well
     * before the next one arrives, so the count never accumulates past 1 and the lockout
     * threshold (5) is never approached.
     */
    @Test
    fun `one wrong entry every 12 hours for 5 days, with real unlocks between, never locks out`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")

        repeat(10) {
            // 10 * 12h = 120h = 5 days
            assertEquals(AppLockVerifyResult.Wrong, appLock.verify("000000"))
            assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), appLock.verify("111111"), "the real unlock between each pair")
            h.platform.monotonicClock.advanceBy(TWELVE_HOURS_MS)
        }

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), appLock.verify("111111"), "never once locked out across the whole run")
    }

    /**
     * The complement of the test above, inside a single leak window: five wrong entries within
     * one hour DO lock out — the leak is 4h-scale, not fast enough to save a burst.
     */
    @Test
    fun `five wrong entries inside one hour lock out, the leak is too slow to save a burst`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")

        // 5 wrong entries, 10 minutes apart (40 minutes elapsed BETWEEN them) — well inside
        // the hour, and well inside the 4h leak window, so none is forgiven. The gap is
        // BETWEEN calls only — nothing advances after the 5th, so the 30s step it arms is
        // still live for the very next line.
        assertEquals(AppLockVerifyResult.Wrong, appLock.verify("000000"))
        repeat(4) {
            h.platform.monotonicClock.advanceBy(10 * 60_000L)
            assertEquals(AppLockVerifyResult.Wrong, appLock.verify("000000"))
        }

        // The 6th attempt, checked immediately after the 5th — no further advance — so the
        // lockout the 5th just armed cannot have already expired by the time this reads it.
        assertIs<AppLockVerifyResult.LockedOut>(appLock.verify("111111"), "the 5th wrong entry arms a lockout the very next attempt hits")
    }

    /**
     * A wrong entry every 3.5 hours: under a true leak (one strike per 4 h) the count stays at
     * two or three and never reaches the threshold. Resetting the leak's reference on every
     * wrong entry threw each partial interval away, so the count climbed by one per typo.
     */
    @Test
    fun `a wrong entry every three and a half hours never locks out, because each partial interval is kept`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")

        repeat(12) { n ->
            assertEquals(AppLockVerifyResult.Wrong, appLock.verify("000000"), "typo $n must be an ordinary wrong entry, not a lockout")
            h.platform.monotonicClock.advanceBy(THREE_AND_A_HALF_HOURS_MS)
        }
    }

    @Test
    fun `after a reboot the leak restarts from the boot instead of never running`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        repeat(4) { appLock.verify("000000") }

        h.platform.monotonicClock.reboot()
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), appLock.verify("111111"), "four strikes are not a lockout")
        h.platform.monotonicClock.advanceBy(FOUR_HOURS_MS)

        assertEquals(
            AppLockVerifyResult.Wrong,
            appLock.verify("000000"),
            "one strike leaked on the new boot, so this is the 4th, not the 5th",
        )
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), appLock.verify("111111"), "and the real PIN still opens")
    }

    /**
     * A phone whose boot count cannot be read cannot tell a reboot from a clock that went
     * backwards. The deadline must fail closed at its own step, never at the old uptime.
     */
    @Test
    fun `a lockout never outlasts its own step when a reboot goes uncounted`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        h.platform.monotonicClock.advanceBy(FIVE_DAYS_MS) // five days of uptime before the typos
        repeat(5) { appLock.verify("000000") }

        h.platform.monotonicClock.rebootWithoutCount()
        h.platform.monotonicClock.advanceBy(60_000L)

        val result = appLock.verify("111111")
        if (result is AppLockVerifyResult.LockedOut) {
            assertTrue(
                result.remainingMillis <= FIRST_STEP_MS,
                "the 30 s step must not become a wait as long as the old uptime: ${result.remainingMillis} ms",
            )
        }
    }

    @Test
    fun `every PIN change in the decoy session costs a strike, so probing through changes locks out`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        appLock.setDecoy("222222")

        var current = "222222"
        val guesses = listOf("300000", "300001", "300002", "300003", "300004")
        guesses.forEach { guess ->
            assertEquals(AppLockChangeResult.Success, appLock.changeDecoy(current, guess))
            current = guess
        }

        assertIs<AppLockChangeResult.LockedOut>(
            appLock.changeDecoy(current, "300005"),
            "five changes are five strikes — the sixth attempt meets the lockout, as a sixth PIN would",
        )
    }

    /**
     * The oracle itself: a change to the REAL PIN reports success and writes nothing, so a
     * later re-auth with it fails. Every probe that misses must cost what a lock-screen guess
     * costs.
     */
    @Test
    fun `a probe that misses costs a strike just like the one that hits`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")
        appLock.setDecoy("222222")

        appLock.changeDecoy("222222", "400000") // a miss: 400000 becomes the second PIN

        assertEquals("1", h.session.get(SyncKeys.AL_FAIL), "the miss must not have been free")
    }

    @Test
    fun `a real-session PIN change costs a strike too, so the two pages behave alike`() = runTest {
        val h = Harness()
        val appLock = h.appLock()
        appLock.set("111111")

        assertEquals(AppLockChangeResult.Success, appLock.changeReal("111111", "555555"))

        assertEquals("1", h.session.get(SyncKeys.AL_FAIL))
    }

    private companion object {
        const val THREE_AND_A_HALF_HOURS_MS = 210 * 60 * 1000L
        const val FOUR_HOURS_MS = 4 * 60 * 60 * 1000L
        const val FIVE_DAYS_MS = 5 * 24 * 60 * 60 * 1000L
        const val FIRST_STEP_MS = 30_000L
        const val TWELVE_HOURS_MS = 12 * 60 * 60 * 1000L

        const val MAX_LOCKOUT_STEP_MS = 30 * 60_000L
    }
}
