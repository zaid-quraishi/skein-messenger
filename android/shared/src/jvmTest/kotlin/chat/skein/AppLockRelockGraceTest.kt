package chat.skein

import chat.skein.data.AppLockSlot
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class AppLockRelockGraceTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private suspend fun realSession(timeout: String? = null, platform: TestPlatform = TestPlatform()): AppContainer {
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setRelockTimeout(timeout)
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == LockState.Real } } }
        return c
    }

    @Test
    fun `Immediately (the default) relocks the instant the app backgrounds, no foreground round trip needed`() = runTest {
        val c = realSession(timeout = null) // null = Immediately, AppLockRepository's own default

        c.onBackgrounded()

        assertEquals(LockState.Locked, c.lockState.value, "the default timeout must relock on ON_STOP itself, not wait for ON_START")
        assertEquals(Route.Locked, c.route.value)
    }

    @Test
    fun `a 1 minute timeout does not relock on backgrounding alone`() = runTest {
        val c = realSession(timeout = "1m")

        c.onBackgrounded()

        assertEquals(LockState.Real, c.lockState.value, "1 minute means the clock starts, not an immediate lock")
    }

    @Test
    fun `a 1 minute timeout relocks on the NEXT foreground once a minute has actually passed`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setRelockTimeout("1m")
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == LockState.Real } } }

        c.onBackgrounded()
        platform.monotonicClock.advanceBy(61_000L)
        var stateWhenForegrounded: LockState? = null
        val watcher = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
            c.foregrounded.collect { if (it) stateWhenForegrounded = c.lockState.value }
        }
        c.onForegrounded()
        watcher.cancel()

        assertEquals(LockState.Locked, c.lockState.value, "a minute passed while away — the next foreground must be the one that relocks")
        assertEquals(Route.Locked, c.route.value)
        assertEquals(LockState.Locked, stateWhenForegrounded, "already Locked when `foregrounded` became true")
    }

    @Test
    fun `a 1 minute timeout does NOT relock on a foreground that arrives before the minute is up`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setRelockTimeout("1m")
        c.chatListOrGate()
        c.unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == LockState.Real } } }

        c.onBackgrounded()
        platform.monotonicClock.advanceBy(10_000L) // only 10s of the 60s away
        c.onForegrounded()

        assertEquals(LockState.Real, c.lockState.value, "too soon — the session must still be open")
    }

    @Test
    fun `setting the wall clock back an hour still relocks once the monotonic clock says 5 minutes passed`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "5m", platform = platform)

        c.onBackgrounded()
        platform.monotonicClock.advanceBy(6 * 60_000L) // six real minutes away
        platform.clock.advanceBy(-60 * 60_000L) // …and the holder set the phone's time back an hour
        c.onForegrounded()

        assertEquals(LockState.Locked, c.lockState.value, "a wall-clock timer would read this as 54 minutes in the future and open")
    }

    @Test
    fun `moving the wall clock forward hours does not relock inside a 5 minute timeout`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "5m", platform = platform)

        c.onBackgrounded()
        platform.monotonicClock.advanceBy(60_000L) // one real minute away
        platform.clock.advanceBy(3 * 60 * 60_000L) // the wall clock jumped three hours
        c.onForegrounded()

        assertEquals(LockState.Real, c.lockState.value, "only the monotonic minute counts, and it is inside the timeout")
    }

    @Test
    fun `a trusted excursion does not relock under Immediately`() = runTest {
        val c = realSession(timeout = null)

        c.beginTrustedExcursion() // e.g. the photo picker
        c.onBackgrounded()
        c.onForegrounded()
        c.endTrustedExcursion() // the result arrives after ON_START

        assertEquals(LockState.Real, c.lockState.value, "a photo pick must not ask for the PIN")
    }

    @Test
    fun `an excursion away longer than 5 minutes relocks on return`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = null, platform = platform)

        c.beginTrustedExcursion()
        c.onBackgrounded()
        platform.monotonicClock.advanceBy(6 * 60_000L) // an abandoned picker
        c.onForegrounded()

        assertEquals(LockState.Locked, c.lockState.value, "the excursion is bounded")
    }

    @Test
    fun `an excursion whose result arrives while backgrounded is a departure from that moment`() = runTest {
        val c = realSession(timeout = null)

        c.beginTrustedExcursion() // the App lock page's fingerprint-enable prompt
        c.onBackgrounded() // the owner pressed Home over it
        c.endTrustedExcursion() // the system cancels the prompt: the result arrives in the background

        assertEquals(LockState.Locked, c.lockState.value, "Immediately means the lock takes at that moment")
    }

    @Test
    fun `a PIN proven in the system's own Activity keeps the chat-lock visit but asks for the app lock`() = runTest {
        val c = realSession(timeout = null)
        val departures = c.departures.value

        c.beginTrustedExcursion() // chat lock's prompt
        c.onBackgrounded() // ConfirmLockPassword stops the app
        c.endTrustedExcursion(returning = true) // the PIN is proven: the answer, still away
        c.onForegrounded() // the PIN Activity finishes and the app resumes

        assertEquals(LockState.Locked, c.lockState.value, "the device PIN does not open the app lock")
        assertEquals(departures, c.departures.value, "and the Locked chats visit is not ended")
    }

    @Test
    fun `a cancelled system PIN screen asks for the app lock, since a return through Home arrives the same way`() = runTest {
        val c = realSession(timeout = null)
        val departures = c.departures.value

        c.beginTrustedExcursion() // chat lock's prompt
        c.onBackgrounded() // ConfirmLockPassword stops the app
        c.endTrustedExcursion(returning = false) // the cancel, delivered as the app restarts
        c.onForegrounded() // ON_START, milliseconds later

        assertEquals(LockState.Locked, c.lockState.value, "the app lock asks: Home and back cannot be told from Back")
        assertEquals(departures + 1, c.departures.value, "and it counts as leaving, once")
    }

    @Test
    fun `under 1 minute, a device PIN proven after four minutes away asks for the app lock`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "1m", platform = platform)

        c.beginTrustedExcursion()
        c.onBackgrounded()
        platform.monotonicClock.advanceBy(4 * 60_000L)
        c.endTrustedExcursion(returning = true)
        c.onForegrounded()

        assertEquals(LockState.Locked, c.lockState.value, "the minute ran from leaving, not from the answer")
    }

    @Test
    fun `under 1 minute, a cancelled PIN screen after four minutes away asks for the app lock`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "1m", platform = platform)

        c.beginTrustedExcursion()
        c.onBackgrounded()
        platform.monotonicClock.advanceBy(4 * 60_000L)
        c.endTrustedExcursion(returning = false)
        c.onForegrounded()

        assertEquals(LockState.Locked, c.lockState.value)
    }

    @Test
    fun `under 1 minute, a device PIN proven ten seconds after leaving costs nothing`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "1m", platform = platform)

        c.beginTrustedExcursion()
        c.onBackgrounded()
        platform.monotonicClock.advanceBy(10_000L)
        c.endTrustedExcursion(returning = true)
        c.onForegrounded()

        assertEquals(LockState.Real, c.lockState.value, "inside the minute, the app stays open")
    }

    @Test
    fun `under 5 minutes, twenty minutes away asks for the app lock though the bound job never ran`() = runTest {
        val platform = TestPlatform()
        val c = realSession(timeout = "5m", platform = platform)

        c.beginTrustedExcursion()
        c.onBackgrounded()
        platform.monotonicClock.advanceBy(20 * 60_000L) // the device slept: the bound's delay never fired
        c.endTrustedExcursion(returning = true)
        c.onForegrounded()

        assertEquals(LockState.Locked, c.lockState.value)
    }

    /**
     * The platform's launch points reach the container through the seam it attaches to at
     * construction.
     */
    @Test
    fun `a launch reported through the platform seam is a trusted excursion, and a launch that throws ends it`() = runTest {
        val platform = object : TestPlatform() {
            override val excursions = chat.skein.platform.TrustedExcursions()
        }
        val c = realSession(timeout = null, platform = platform)

        platform.excursions.begin() // e.g. AndroidMediaPlatform opening the photo picker
        c.onBackgrounded()
        assertEquals(LockState.Real, c.lockState.value, "the seam must reach the container's relock timer")
        c.onForegrounded()

        runCatching { platform.excursions.around { error("no Activity resolves this intent") } }
        c.onBackgrounded()
        assertEquals(LockState.Locked, c.lockState.value, "a failed launch must not exempt the next Home press")
    }

    /**
     * A share sheet is a fire-and-forget launch with no result, and on most phones it opens
     * over the app: the Activity pauses and never stops, so no ON_STOP/ON_START pair ever ends
     * the excursion. The app resuming is its end. Left in flight, the flag exempted the next
     * Home press, hours later, from Immediately.
     */
    @Test
    fun `a share sheet that never stopped the app ends its excursion when the app resumes`() = runTest {
        val platform = object : TestPlatform() {
            override val excursions = chat.skein.platform.TrustedExcursions()
        }
        val c = realSession(timeout = null, platform = platform)

        platform.excursions.around { } // the chooser opens over the app: paused, never stopped
        platform.excursions.resumed() // dismissed: the Activity resumes, no ON_STOP/ON_START between
        c.onBackgrounded() // later, Home

        assertEquals(LockState.Locked, c.lockState.value, "Immediately must hold after a share sheet was dismissed")
    }

    /**
     * A result-carrying excursion (a picker, a prompt) ends on its result, never on a resume:
     * the chat-lock prompt's credential screen resumes the app under it before its answer.
     */
    @Test
    fun `a resume does not end an excursion that is waiting for its result`() = runTest {
        val platform = object : TestPlatform() {
            override val excursions = chat.skein.platform.TrustedExcursions()
        }
        val c = realSession(timeout = null, platform = platform)

        platform.excursions.begin() // chat-lock's prompt
        platform.excursions.resumed()
        c.onBackgrounded() // its device-credential screen stops the app

        assertEquals(LockState.Real, c.lockState.value, "the owner is mid-flow in a prompt the app opened")
    }

    @Test
    fun `the decoy relocks on exactly the cadence the real session does`() = runTest {
        for (timeout in listOf(null, "1m")) {
            val platform = TestPlatform()
            val c = AppContainer(platform).also { booted += it }
            c.session.save(token = "t", userId = "u1", deviceId = "d1")
            c.appLock.set("111111")
            c.appLock.setDecoy("222222")
            c.appLock.setRelockTimeout(timeout)
            c.chatListOrGate()
            c.unlock("222222")
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == LockState.Decoy } } }

            c.onBackgrounded()
            if (timeout == null) {
                assertEquals(LockState.Locked, c.lockState.value, "Immediately relocks the decoy at ON_STOP, as it does the real app")
                continue
            }
            assertEquals(LockState.Decoy, c.lockState.value, "1 minute: not yet")
            platform.monotonicClock.advanceBy(61_000L)
            c.onForegrounded()
            assertEquals(LockState.Locked, c.lockState.value, "1 minute: relocked on the return, as the real app is")
        }
    }

    @Test
    fun `a link opened through the shared UI is a trusted excursion`() = runTest {
        val platform = object : TestPlatform() {
            override val excursions = chat.skein.platform.TrustedExcursions()
        }
        val c = realSession(timeout = null, platform = platform)
        val opened = mutableListOf<String>()
        val browser = object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                opened += uri
            }
        }

        chat.skein.ui.excursionUriHandler(browser, platform.excursions).openUri("https://example.com/a-link-preview")
        c.onBackgrounded() // the browser stops the app

        assertEquals(listOf("https://example.com/a-link-preview"), opened, "seed check: the platform's handler opened it")
        assertEquals(LockState.Real, c.lockState.value, "a link must not ask for the PIN on the way back")
    }

    @Test
    fun `an excursion that never left the foreground does not exempt the next Home press`() = runTest {
        val c = realSession(timeout = null)

        c.beginTrustedExcursion() // a launch that failed, or a prompt shown in-window
        c.endTrustedExcursion()
        c.onBackgrounded()

        assertEquals(LockState.Locked, c.lockState.value)
    }

    @Test
    fun `an active call suppresses the Immediately relock on backgrounding`() = runTest {
        val c = realSession(timeout = null)
        // Puts the call machine into a state relock()'s own callActive() guard checks — driven
        // through the real CallController rather than a fake, so this proves the SAME guard
        // `relock()` always consults, not a parallel one this test invents.
        val bus = c.callBus
        c.callController.start()
        // The bus keeps nothing for a late subscriber, and `start()` subscribes on another
        // thread.
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { bus.subscribers.first { it > 0 } } }
        bus.emit(chat.skein.net.SocketEvent.CallOffer("cid", 1L, "u9", "Asha", "sdp", kind = "voice"))
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { c.callController.state.first { it is chat.skein.call.CallState.IncomingRinging } }
        }

        c.onBackgrounded()

        assertEquals(LockState.Real, c.lockState.value, "a ringing call must suppress the relock, exactly as an active one does")
    }

    @Test
    fun `once relocked, the next onForegrounded does not reconnect the socket`() = runTest {
        val c = realSession(timeout = null)
        c.onBackgrounded()
        assertEquals(LockState.Locked, c.lockState.value, "seed check: the Immediately timeout already relocked on backgrounding")

        c.onForegrounded()
        // Real time for the launch a reconnect would be.
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(400) }

        assertEquals(false, c.socket.wantedNow, "still Locked — the PIN has not been entered, so nothing may reconnect")
    }
}
