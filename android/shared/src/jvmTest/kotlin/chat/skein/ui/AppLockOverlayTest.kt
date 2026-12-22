package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.data.AppLockSlot
import chat.skein.data.SyncKeys
import chat.skein.platform.AppLockBiometricResult
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockOverlayTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val watchers = CoroutineScope(SupervisorJob())
    private val sent = ConcurrentLinkedQueue<String>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        watchers.cancel()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private class Rig(val c: AppContainer, val platform: TestPlatform)

    private suspend fun locked(decoy: Boolean = true, fingerprint: AppLockSlot? = null): Rig {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            if (request.method ==
                HttpMethod.Delete
            ) {
                respond("", HttpStatusCode.NoContent)
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set("111111")
        if (decoy) c.appLock.setDecoy("222222")
        fingerprint?.let { c.appLock.enableFingerprint(it) }
        c.boot()
        assertEquals(Route.Locked, c.route.value)
        return Rig(c, platform)
    }

    private suspend fun awaitLock(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == expected } } }

    private suspend fun shown(vm: LockViewModel): LockUi = withContext(Dispatchers.Default) {
        vm.onShown()
        delay(SETTLE_MS)
        vm.ui.value
    }

    /** Every value the overlay renders from, in order, while [block] runs. */
    private suspend fun sequenceOf(vm: LockViewModel, block: suspend () -> Unit): List<LockUi> {
        val seen = ConcurrentLinkedQueue<LockUi>()
        val job = watchers.launch(Dispatchers.Unconfined) { vm.ui.collect { seen += it } }
        block()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        job.cancel()
        return seen.toList()
    }

    @Test
    fun `the real PIN and the second PIN take the overlay through the same LockUi sequence`() = runTest {
        val real = locked()
        val realVm = screens.open(LockViewModel(real.c))
        shown(realVm)
        val realSequence = sequenceOf(realVm) { realVm.submit("111111") }
        awaitLock(real.c, LockState.Real)

        val decoy = locked()
        val decoyVm = screens.open(LockViewModel(decoy.c))
        shown(decoyVm)
        val decoySequence = sequenceOf(decoyVm) { decoyVm.submit("222222") }
        awaitLock(decoy.c, LockState.Decoy)

        assertEquals(realSequence, decoySequence, "no value the overlay draws may tell the two PINs apart")
    }

    @Test
    fun `a wrong PIN differs only by the generic error, whether or not a second PIN exists`() = runTest {
        val withSecond = locked(decoy = true)
        val a = screens.open(LockViewModel(withSecond.c))
        shown(a)
        a.submit("999999")
        val afterA = withContext(Dispatchers.Default) { withTimeout(10.seconds) { a.ui.first { it.wrong } } }

        val withoutSecond = locked(decoy = false)
        val b = screens.open(LockViewModel(withoutSecond.c))
        shown(b)
        b.submit("999999")
        val afterB = withContext(Dispatchers.Default) { withTimeout(10.seconds) { b.ui.first { it.wrong } } }

        assertEquals(afterA, afterB)
        assertEquals(LockUi(wrong = true), afterA.copy(lockedOutUntil = null), "the error line and nothing else")
        assertEquals(LockState.Locked, withSecond.c.lockState.value)
    }

    @Test
    fun `the overlay offers the finger the same way whichever session it opens`() = runTest {
        val toReal = screens.open(LockViewModel(locked(fingerprint = AppLockSlot.Real).c))
        val toDecoy = screens.open(LockViewModel(locked(fingerprint = AppLockSlot.Decoy).c))

        assertEquals(shown(toReal), shown(toDecoy), "LockUi carries no target")
        assertTrue(toReal.ui.value.fingerprint)
    }

    @Test
    fun `a finger to the real chats and a finger to the empty app take the overlay through the same sequence`() = runTest {
        val toReal = locked(fingerprint = AppLockSlot.Real)
        val realVm = screens.open(LockViewModel(toReal.c))
        shown(realVm)
        val realSequence = sequenceOf(realVm) { realVm.fingerprint() }
        awaitLock(toReal.c, LockState.Real)

        val toDecoy = locked(fingerprint = AppLockSlot.Decoy)
        val decoyVm = screens.open(LockViewModel(toDecoy.c))
        shown(decoyVm)
        val decoySequence = sequenceOf(decoyVm) { decoyVm.fingerprint() }
        awaitLock(toDecoy.c, LockState.Decoy)

        assertEquals(realSequence, decoySequence, "no value the overlay draws may tell the finger's two targets apart")
    }

    @Test
    fun `the finger never reopens the last session, in either direction`() = runTest {
        // Set to the empty app; the owner last opened the REAL chats with the real PIN.
        val toDecoy = locked(fingerprint = AppLockSlot.Decoy)
        toDecoy.c.unlock("111111")
        awaitLock(toDecoy.c, LockState.Real)
        toDecoy.c.relock()
        val a = screens.open(LockViewModel(toDecoy.c))
        shown(a)
        a.fingerprint()
        awaitLock(toDecoy.c, LockState.Decoy)

        // Set to the real chats; the last session was the empty app, opened by the second PIN.
        val toReal = locked(fingerprint = AppLockSlot.Real)
        toReal.c.unlock("222222")
        awaitLock(toReal.c, LockState.Decoy)
        toReal.c.relock()
        val b = screens.open(LockViewModel(toReal.c))
        shown(b)
        b.fingerprint()
        awaitLock(toReal.c, LockState.Real)
    }

    @Test
    fun `a finger opens the session al_bio names, through the same entry a PIN uses`() = runTest {
        val decoyRig = locked(fingerprint = AppLockSlot.Decoy)
        val vm = screens.open(LockViewModel(decoyRig.c))
        shown(vm)

        vm.fingerprint()
        awaitLock(decoyRig.c, LockState.Decoy)

        assertEquals("1", decoyRig.c.session.get(SyncKeys.AL_QUIET), "a finger-opened decoy is the PIN-opened decoy")
        assertIs<Route.Decoy>(decoyRig.c.route.value)
    }

    @Test
    fun `an invalidated key turns the finger off on the overlay and leaves the PIN field`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        rig.platform.appLockBiometric.invalidate() // a finger was added in the phone's Settings

        val ui = shown(screens.open(LockViewModel(rig.c)))

        assertFalse(ui.fingerprint, "probe() runs each time the overlay appears, before any prompt")
        assertEquals("reset", rig.c.session.get(SyncKeys.AL_BIO))
        assertTrue(rig.platform.appLockBiometric.disableCalls > 0, "the dead key is deleted")
    }

    @Test
    fun `the prompt opens by itself once per foreground, and a dismissal does not reopen it`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)
        rig.platform.appLockBiometric.nextResult = AppLockBiometricResult.Cancelled // "Use PIN"

        vm.autoOpen()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        vm.autoOpen() // recomposition, or the prompt's own coming and going
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(1, rig.platform.appLockBiometric.authenticateCalls, "never a loop back into the prompt")
        assertEquals(LockState.Locked, rig.c.lockState.value)

        rig.c.onBackgrounded() // a real departure re-arms it (ON_STOP and ON_START are ~700 ms apart)
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        rig.c.onForegrounded()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        vm.autoOpen()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        assertEquals(2, rig.platform.appLockBiometric.authenticateCalls)
    }

    @Test
    fun `a stop raised while the prompt showed does not re-arm the auto-open`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)
        val prompt = CompletableDeferred<AppLockBiometricResult>()
        rig.platform.appLockBiometric.hold = prompt

        vm.autoOpen() // the prompt opens by itself
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        rig.c.onBackgrounded() // a stop the prompt's own window raised
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        prompt.complete(AppLockBiometricResult.Cancelled) // "Use PIN"
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        rig.c.onForegrounded()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        vm.autoOpen()
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(1, rig.platform.appLockBiometric.authenticateCalls, "Use PIN must leave the PIN field, not reopen the prompt")
    }

    @Test
    fun `inside an open session nothing calls the fingerprint prompt`() = runTest {
        for ((pin, state) in listOf("111111" to LockState.Real, "222222" to LockState.Decoy)) {
            val rig = locked(fingerprint = AppLockSlot.Real)
            val vm = screens.open(LockViewModel(rig.c))
            shown(vm)
            vm.submit(pin)
            awaitLock(rig.c, state)
            val before = rig.platform.appLockBiometric.authenticateCalls

            vm.fingerprint()
            vm.autoOpen()
            withContext(Dispatchers.Default) { delay(SETTLE_MS) }

            assertEquals(before, rig.platform.appLockBiometric.authenticateCalls, "no prompt from inside $state")
            assertEquals(state, rig.c.lockState.value)
        }
    }

    @Test
    fun `a PIN match closes a prompt still open, and its late answer changes nothing`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)
        val prompt = CompletableDeferred<AppLockBiometricResult>()
        rig.platform.appLockBiometric.hold = prompt

        vm.fingerprint() // the prompt is up
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        vm.submit("222222") // …and the owner types the second PIN instead
        awaitLock(rig.c, LockState.Decoy)

        assertTrue(prompt.isCompleted, "the open prompt was cancelled by the PIN match")
        assertEquals(LockState.Decoy, rig.c.lockState.value, "a finger can never move an open session")
    }

    @Test
    fun `a finger works during a PIN lockout and leaves the lockout as it was`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        repeat(5) { rig.c.appLock.verify("000000") }
        val vm = screens.open(LockViewModel(rig.c))
        val ui = shown(vm)
        assertTrue(ui.lockedOutUntil != null, "seed check: the overlay shows the lockout")

        vm.fingerprint()
        awaitLock(rig.c, LockState.Real)

        assertEquals("5", rig.c.session.get(SyncKeys.AL_FAIL), "al_fail untouched")
    }

    @Test
    fun `Forgot PIN revokes this device while Locked, wipes the lock and lands on the sign-in screen`() = runTest {
        listOf(true, false).forEach { withExtras ->
            sent.clear()
            val rig = locked(decoy = withExtras, fingerprint = if (withExtras) AppLockSlot.Decoy else null)
            val vm = screens.open(LockViewModel(rig.c))
            shown(vm)

            vm.forgot()
            withContext(Dispatchers.Default) { withTimeout(10.seconds) { rig.c.route.first { it == Route.Auth } } }

            assertTrue("DELETE /api/v1/devices/d1" in sent, "the revoke reaches the server while Locked: $sent")
            assertNull(rig.c.session.peek())
            assertFalse(rig.c.appLock.isArmed(), "both slots gone")
            assertNull(rig.c.session.get(SyncKeys.AL_BIO))
            assertFalse(rig.platform.appLockMarker.exists(), "the marker gone")
            assertTrue(rig.platform.appLockBiometric.disableCalls > 0, "the Keystore key gone")
            assertEquals(LockState.Off, rig.c.lockState.value)
        }
    }

    @Test
    fun `the typed confirmation is the fixed word RESET, in any case, and nothing else`() {
        assertTrue(forgotConfirmed("RESET"))
        assertTrue(forgotConfirmed("reset"), "the keyboard's default lowercase")
        assertTrue(forgotConfirmed(" Reset "))
        assertFalse(forgotConfirmed("rese"))
        assertFalse(forgotConfirmed("me"), "never the username")
    }

    @Test
    fun `the entry that starts a lockout shows it at once`() = runTest {
        val rig = locked()
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)

        repeat(5) {
            vm.submit("000000")
            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) { vm.ui.first { !it.busy && (it.wrong || it.lockedOutUntil != null) } }
            }
        }

        assertTrue(vm.ui.value.lockedOutUntil != null, "the countdown starts with the entry that started the lockout: ${vm.ui.value}")
    }

    @Test
    fun `every entry that does not open the app clears the field`() = runTest {
        val rig = locked()
        repeat(5) { rig.c.appLock.verify("000000") } // a lockout already running
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)
        val clears = java.util.concurrent.atomic.AtomicInteger()
        val job = watchers.launch(Dispatchers.Unconfined) {
            vm.fieldEvents.collect {
                if (it ==
                    LockFieldEvent.Clear
                ) {
                    clears.incrementAndGet()
                }
            }
        }

        vm.submit("111111") // refused: locked out
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (clears.get() == 0) delay(5) } }
        job.cancel()

        assertEquals(1, clears.get())
    }

    @Test
    fun `a cancelled fingerprint prompt hands the focus back to the PIN field`() = runTest {
        val rig = locked(fingerprint = AppLockSlot.Real)
        val vm = screens.open(LockViewModel(rig.c))
        shown(vm)
        rig.platform.appLockBiometric.nextResult = AppLockBiometricResult.Cancelled
        val focus = java.util.concurrent.atomic.AtomicInteger()
        val job = watchers.launch(Dispatchers.Unconfined) {
            vm.fieldEvents.collect {
                if (it ==
                    LockFieldEvent.Focus
                ) {
                    focus.incrementAndGet()
                }
            }
        }

        vm.fingerprint()
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (focus.get() == 0) delay(5) } }
        job.cancel()

        assertEquals(1, focus.get())
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}
