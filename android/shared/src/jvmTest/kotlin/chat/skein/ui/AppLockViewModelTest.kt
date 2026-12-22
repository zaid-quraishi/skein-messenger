package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.data.AppLockSlot
import chat.skein.data.AppLockVerifyResult
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.TestPlatform
import chat.skein.resources.Res
import chat.skein.resources.app_lock_changed
import chat.skein.resources.app_lock_must_differ
import chat.skein.resources.app_lock_second_added_fingerprint
import chat.skein.resources.app_lock_wrong
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [AppLockViewModel] — the App lock page's owner flows end to end. */
class AppLockViewModelTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * `GET /me/pin` answers [twoStepArmed]; everything else a test does not otherwise script
     * is a loud 500, [TestPlatform]'s own default philosophy applied explicitly. Takes the
     * [TestPlatform] rather than building one, so a test that needs to drive or read the
     * fingerprint seam directly (`enableCalls`, `availability`) keeps its own concrete
     * reference — `c.platform` is typed as [chat.skein.platform.Platform] and does not expose
     * either.
     */
    private fun realContainer(platform: TestPlatform = TestPlatform(), twoStepArmed: Boolean = false): AppContainer {
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/me/pin")) {
                respond(
                    "{\"enabled\":$twoStepArmed}",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respondError(HttpStatusCode.InternalServerError)
            }
        }
        return AppContainer(platform)
    }

    /**
     * Every mutating [AppLockViewModel] method is a plain `fun` that launches into
     * `viewModelScope` on a real dispatcher ([Dispatchers.Default] —
     * `SettingsRelaySnapshotTest`'s own reason: this ViewModel's `refresh()` makes a real Ktor
     * call through the mock engine, which does not cooperate with `runTest`'s virtual clock).
     * That opens a real race a naive `vm.ui.first { !it.busy }` right after calling an action
     * would lose: the launch has not necessarily been picked up by the thread pool yet, so
     * `busy` can still read its STALE `false` from before the call, and `first{}` returns
     * instantly having waited for nothing. Waiting for `busy` to be OBSERVED true first closes
     * it — every action sets it as the very first thing its coroutine body does.
     */
    private suspend fun awaitIdle(vm: AppLockViewModel) = withContext(Dispatchers.Default) {
        // 60s, not a tighter bound: this repo's own full Android check list runs
        // detekt/lintDebug/assembleDebug as concurrent Gradle workers competing for every CPU
        // core, and `Dispatchers.Default`'s thread pool is sized off that same core count — seen
        // in practice to starve a queued launch for well over 20s under that combined load. A
        // real hang still fails this test; it only takes longer to report one.
        // An action with nothing slow in it (the decoy page's local-only refresh) can finish before
        // this ever looks, so a busy that is never seen within a moment is an action already done
        // — waiting for it would hang for the whole minute.
        withTimeoutOrNull(BUSY_SEEN_MS) { while (!vm.ui.value.busy) delay(1) }
        withTimeout(60.seconds) {
            while (vm.ui.value.busy) delay(1)
        }
    }

    /**
     * [DecoyNoNetworkTest.enterDecoy]'s own shape and reason: `enterUnlocked` is dispatched
     * onto `appScope`, a real dispatcher, so `runTest`'s virtual scheduler must be escaped to
     * wait for it. [awaitIdle]'s own docblock has the reason for the generous timeout.
     */
    private suspend fun enterDecoy(c: AppContainer, realPin: String, decoyPin: String) {
        assertEquals(Route.Locked, c.chatListOrGate())
        val result = c.unlock(decoyPin)
        assertIs<AppLockVerifyResult.Matched>(result)
        assertEquals(AppLockSlot.Decoy, result.slot)
        withContext(Dispatchers.Default) {
            withTimeout(60.seconds) { c.lockState.first { it == LockState.Decoy } }
        }
    }

    // --- reading the page (real session) -----------------------------------------------------

    @Test
    fun `a fresh real session with no PIN reads armed false and is not the decoy page`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        assertEquals(false, vm.ui.value.armed)
        assertFalse(vm.ui.value.decoySession)
        assertFalse(vm.ui.value.hasDecoy)
    }

    @Test
    fun `the recommend-Two-step line reads the real account's own state`() = runTest {
        val c = realContainer(twoStepArmed = true)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        // The network read lands after the page's local facts, so wait for it.
        withContext(Dispatchers.Default) { withTimeout(60.seconds) { vm.ui.first { it.twoStepPinArmed != null } } }

        assertEquals(true, vm.ui.value.twoStepPinArmed, "a healthy real-session read must reflect the true account state")
    }

    @Test
    fun `turnOn arms the lock, moves LockState to Real, and the new PIN verifies`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.turnOn("135790")
        awaitIdle(vm)

        assertEquals(true, vm.ui.value.armed)
        assertEquals(LockState.Real, c.lockState.value, "arming inside a running session sets Real")
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("135790"))
    }

    @Test
    fun `changePin with the wrong current PIN reports app_lock_wrong and changes nothing`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.changePin("000000", "222222")
        awaitIdle(vm)

        assertEquals(Res.string.app_lock_wrong, vm.ui.value.error)
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("111111"), "the original PIN must still be the one that verifies")
    }

    @Test
    fun `changePin in a decoy session edits ONLY the decoy slot, and the real PIN is a no-op there`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        enterDecoy(c, "111111", "222222")

        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        assertTrue(vm.ui.value.decoySession, "the page must know it is the decoy's own")

        vm.changePin("111111", "999999")
        awaitIdle(vm)
        assertEquals(Res.string.app_lock_wrong, vm.ui.value.error)
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("111111"), "slot 0 must be untouched")

        vm.changePin("222222", "333333")
        awaitIdle(vm)
        assertNull(vm.ui.value.error)
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("333333", AppLockSlot.Decoy))
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("111111", AppLockSlot.Real), "and slot 0 is still exactly as it was")
    }

    @Test
    fun `setSecondPin turns hasDecoy on, and a collision with the real PIN is refused`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.setSecondPin("111111", "111111")
        awaitIdle(vm)
        assertEquals(Res.string.app_lock_must_differ, vm.ui.value.error)
        assertFalse(vm.ui.value.hasDecoy)

        vm.setSecondPin("111111", "222222")
        awaitIdle(vm)
        assertNull(vm.ui.value.error)
        assertTrue(vm.ui.value.hasDecoy)
        assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("222222"))
    }

    @Test
    fun `adding a second PIN while fingerprint opens the chats leaves the confirmation notice`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        vm.enableFingerprint("111111", AppLockSlot.Real)
        awaitIdle(vm)

        vm.setSecondPin("111111", "222222")
        awaitIdle(vm)

        assertEquals(Res.string.app_lock_second_added_fingerprint, vm.ui.value.notice)
    }

    @Test
    fun `adding a second PIN with fingerprint off, or opening the empty app, leaves no notice`() = runTest {
        for (target in listOf(null, AppLockSlot.Decoy)) {
            val c = realContainer()
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.appLock.set("111111")
            if (target != null) {
                c.appLock.setDecoy("333333")
                c.appLock.enableFingerprint(target)
            }
            val vm = screens.open(AppLockViewModel(c))
            awaitIdle(vm)

            vm.setSecondPin("111111", "222222")
            awaitIdle(vm)

            assertNull(vm.ui.value.notice, "fingerprint target $target")
            assertIs<AppLockVerifyResult.Matched>(c.appLock.verify("222222"), "seed check: the second PIN was set")
        }
    }

    @Test
    fun `removeSecondPin clears hasDecoy and turns fingerprint off when it targeted the decoy`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.appLock.enableFingerprint(AppLockSlot.Decoy)
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.removeSecondPin("111111")
        awaitIdle(vm)

        assertFalse(vm.ui.value.hasDecoy)
        assertNull(vm.ui.value.fingerprintTarget, "it never quietly moves the finger to the real chats")
    }

    @Test
    fun `enableFingerprint sets the target, and setFingerprintTarget retargets with no re-enrolment`() = runTest {
        val platform = TestPlatform()
        val c = realContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.enableFingerprint("111111", AppLockSlot.Real)
        awaitIdle(vm)
        assertEquals(AppLockSlot.Real, vm.ui.value.fingerprintTarget)
        val enableCalls = platform.appLockBiometric.enableCalls

        vm.setFingerprintTarget("111111", AppLockSlot.Decoy)
        awaitIdle(vm)
        assertEquals(AppLockSlot.Decoy, vm.ui.value.fingerprintTarget)
        assertEquals(enableCalls, platform.appLockBiometric.enableCalls, "a retarget is not a re-enrolment")

        vm.disableFingerprint("111111")
        awaitIdle(vm)
        assertNull(vm.ui.value.fingerprintTarget)
    }

    @Test
    fun `a fingerprint-off phone with no sensor omits nothing this test can see — biometricAvailability reads through`() = runTest {
        val platform = TestPlatform()
        platform.appLockBiometric.availability = AppLockBiometricAvailability.NoneSaved
        val c = realContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        assertEquals(AppLockBiometricAvailability.NoneSaved, vm.ui.value.biometricAvailability)
    }

    @Test
    fun `setRelockTimeout writes the choice and takes effect in this process at once`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.setRelockTimeout("111111", "5m")
        awaitIdle(vm)

        assertEquals(300_000L, vm.ui.value.relockTimeoutMillis)
        assertEquals(300_000L, c.appLock.relockTimeoutMillis())
    }

    @Test
    fun `turnOffLock with the wrong PIN leaves the lock armed`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.turnOffLock("000000")
        awaitIdle(vm)

        assertEquals(Res.string.app_lock_wrong, vm.ui.value.error)
        assertEquals(true, vm.ui.value.armed)
        assertEquals(LockState.Off, c.lockState.value)
    }

    @Test
    fun `turnOffLock with the right PIN clears the lock and drops LockState to Off`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.armedFromSettings()
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.turnOffLock("111111")
        awaitIdle(vm)

        assertEquals(false, vm.ui.value.armed)
        assertEquals(LockState.Off, c.lockState.value)
        assertFalse(c.appLock.isArmed())
    }

    @Test
    fun `the 6th wrong re-authentication on this page locks it out, like the lock screen`() = runTest {
        // AppLockRepository's own rule (AppLockRepositoryTest's precedent): the 5th wrong
        // entry itself still reports Wrong — it is what TRIPS the lockout for the one after
        // it.
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        repeat(5) {
            vm.changePin("000000", "222222")
            awaitIdle(vm)
        }
        assertEquals(Res.string.app_lock_wrong, vm.ui.value.error, "the 5th entry is still an ordinary wrong entry")

        vm.changePin("000000", "222222")
        awaitIdle(vm)

        assertTrue((vm.ui.value.lockedOutMillis ?: 0L) > 0L, "the 6th wrong entry must report a lockout, not just another wrong-PIN error")
    }

    @Test
    fun `a page opened in the real session reads as the decoy page once the session becomes the decoy`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(60.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        assertFalse(vm.ui.value.decoySession, "seed check")

        c.relock()
        enterDecoy(c, "111111", "222222")

        withContext(Dispatchers.Default) { withTimeout(10.seconds) { vm.ui.first { it.decoySession } } }
        vm.removeSecondPin("222222")
        assertTrue(c.appLock.hasDecoy(), "a real-only action must be refused by the session that is open NOW")
    }

    @Test
    fun `opening the page probes the key, so a fingerprint change made while unlocked shows the reset line`() = runTest {
        val platform = TestPlatform()
        val c = realContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.enableFingerprint(AppLockSlot.Real)
        platform.appLockBiometric.invalidate() // someone added a finger in the phone's Settings

        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        assertTrue(vm.ui.value.fingerprintReset, "the page tells the truth about a change made while unlocked")
        assertNull(vm.ui.value.fingerprintTarget, "and fingerprint unlock reads off")
        assertTrue(platform.appLockBiometric.probeCalls > 0)
    }

    @Test
    fun `the page draws its local facts before a slow network answers`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/me/pin")) {
                delay(SLOW_NETWORK_MS)
                respond(
                    "{\"enabled\":true}",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respondError(HttpStatusCode.InternalServerError)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")

        val vm = screens.open(AppLockViewModel(c))

        withContext(Dispatchers.Default) {
            withTimeout(LOCAL_READ_BOUND_MS) { vm.ui.first { it.armed == true } }
        }
    }

    @Test
    fun `the decoy page recommends the Two-step PIN exactly when the real page does`() = runTest {
        val c = realContainer(twoStepArmed = true)
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(60.seconds) { c.lockState.first { it == LockState.Real } } }
        val real = screens.open(AppLockViewModel(c))
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { real.ui.first { it.twoStepPinArmed == true } } }

        c.relock()
        enterDecoy(c, "111111", "222222")
        val decoy = screens.open(AppLockViewModel(c))
        awaitIdle(decoy)

        assertEquals(true, decoy.ui.value.twoStepPinArmed, "the decoy's refused network read must not decide the line")
    }

    @Test
    fun `setSecondPin, removeSecondPin, setFingerprintTarget and turnOffLock are refused outright in a decoy session`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.appLock.enableFingerprint(AppLockSlot.Decoy)
        enterDecoy(c, "111111", "222222")

        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.setSecondPin("222222", "333333")
        vm.removeSecondPin("222222")
        vm.setFingerprintTarget("222222", AppLockSlot.Real)
        vm.turnOffLock("222222")

        assertNull(vm.ui.value.error, "a REFUSED call, not a wrong-PIN call — it must never even attempt verify()")
        assertTrue(c.appLock.hasDecoy(), "setSecondPin/removeSecondPin must not have touched slot 1")
        assertEquals(AppLockSlot.Decoy, c.appLock.fingerprintTarget(), "setFingerprintTarget must not have retargeted it")
        assertTrue(c.appLock.isArmed(), "turnOffLock must not have cleared the lock from inside the decoy")
        assertEquals(LockState.Decoy, c.lockState.value)
    }

    /**
     * "Turn on" is `set(real)`: a fresh salt, a filler in slot 1, the lockout reset. Reached
     * with a lock already armed — a page left open across a change, a double tap — it would
     * silently throw the second PIN away and hand whoever holds the page a free lockout reset.
     * Only an unarmed page may run it.
     */
    @Test
    fun `turnOn is refused while a lock is already armed`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        repeat(3) { c.appLock.verify("000000") }
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        vm.turnOn("999999")
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), c.appLock.verify("111111"), "the real PIN is untouched")
        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), c.appLock.verify("222222"), "and so is the second")
        assertEquals("3", c.session.get(chat.skein.data.SyncKeys.AL_FAIL), "and the lockout count was not reset")
    }

    @Test
    fun `a relock during Turn off never strands the owner on a lock with no PIN`() = runTest {
        repeat(RACE_ROUNDS) { round ->
            val c = realContainer()
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.appLock.set("111111")
            c.armedFromSettings()
            val vm = screens.open(AppLockViewModel(c))
            awaitIdle(vm)

            vm.turnOffLock("111111")
            c.relock()
            withContext(Dispatchers.Default) { withTimeout(60.seconds) { while (vm.ui.value.busy) delay(1) } }
            withContext(Dispatchers.Default) { delay(SETTLE_MS) }

            val stranded = c.route.value == Route.Locked && c.lockState.value == LockState.Off
            assertFalse(stranded, "round $round: route Locked over LockState Off")
            if (c.route.value == Route.Locked) {
                assertIs<AppLockVerifyResult.Matched>(c.unlock("111111"), "round $round: the owner's PIN still opens it")
            }
            c.appScope.cancel()
        }
    }

    @Test
    fun `arming while backgrounded locks at once under Immediately`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.onBackgrounded()
        c.appLock.set("111111")

        c.armedFromSettings()

        assertEquals(LockState.Locked, c.lockState.value)
    }

    @Test
    fun `a successful change says so, and shows the lockout its strike started`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.armedFromSettings()
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        repeat(4) {
            vm.changePin("000000", "333333")
            awaitIdle(vm)
        }
        assertEquals(null, vm.ui.value.lockedOutMillis, "seed check: four wrong entries are not yet a lockout")

        vm.changePin("111111", "222222")
        awaitIdle(vm)

        assertEquals(Res.string.app_lock_changed, vm.ui.value.done, "the change is confirmed")
        assertTrue(vm.ui.value.lockedOutMillis != null, "and the lockout its strike started is shown")
        assertIs<AppLockVerifyResult.LockedOut>(c.appLock.verify("222222"), "seed check: the store agrees")
    }

    @Test
    fun `the wrong re-authentication that starts a lockout shows it at once`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.armedFromSettings()
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)

        repeat(5) {
            vm.setRelockTimeout("000000", "1m")
            awaitIdle(vm)
        }

        assertTrue(vm.ui.value.lockedOutMillis != null, "the 5th wrong entry started the lockout: ${vm.ui.value}")
    }

    /**
     * Every change on this page answers for the session open now, and under the lock screen no
     * session is open.
     */
    @Test
    fun `a page left composed under the lock screen changes nothing`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        c.relock()

        vm.changePin("111111", "333333")
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), c.appLock.verify("111111"), "the PIN did not change under the lock")
    }

    @Test
    fun `a relock withholds the fingerprint rows until the page has re-read`() = runTest {
        val c = realContainer()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.enableFingerprint(AppLockSlot.Real)
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        val vm = screens.open(AppLockViewModel(c))
        awaitIdle(vm)
        vm.onVisible() // the page's first start
        assertTrue(AppLockRow.Fingerprint in appLockRows(vm.ui.value), "seed check: the row is on the page")

        c.relock()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }

        assertFalse(
            AppLockRow.Fingerprint in appLockRows(vm.ui.value),
            "the page an unlock composes again must not offer the row it read before the lock: ${vm.ui.value}",
        )

        vm.onVisible() // composed again, so started again: the re-read
        awaitIdle(vm)
        assertTrue(AppLockRow.Fingerprint in appLockRows(vm.ui.value), "the row is back once the re-read landed")
    }

    private companion object {
        const val SETTLE_MS = 500L
        const val BUSY_SEEN_MS = 2_000L
        const val RACE_ROUNDS = 8

        /**
         * Far longer than any local read: a page that waits on the network cannot draw in
         * time.
         */
        const val SLOW_NETWORK_MS = 5_000L
        const val LOCAL_READ_BOUND_MS = 3_000L
    }
}
