package chat.skein

import chat.skein.data.AppLockSlot
import chat.skein.data.AppLockVerifyResult
import chat.skein.data.SyncKeys
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class AppLockUnlockTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    private suspend fun awaitLockState(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == expected } } }

    @Test
    fun `a real match ends in LockState Real, Route ChatList, and resumes the spine`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        assertEquals(Route.Locked, c.chatListOrGate())

        val result = c.unlock("111111")

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Real), result)
        awaitLockState(c, LockState.Real)
        assertEquals(Route.ChatList, c.route.value)
        // resumeSpine() ran: the socket was asked to connect (its own state machine moves off
        // Disconnected the instant `connect()` is called, before any real network exists).
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { c.socket.state.first { it != chat.skein.net.SocketState.Disconnected } }
        }
    }

    @Test
    fun `a decoy match ends in LockState Decoy, Route Decoy, al_quiet set, no spine, sender stopped`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        assertEquals(Route.Locked, c.chatListOrGate())

        val result = c.unlock("222222")

        assertEquals(AppLockVerifyResult.Matched(AppLockSlot.Decoy), result)
        awaitLockState(c, LockState.Decoy)
        assertIs<Route.Decoy>(c.route.value)
        assertEquals("1", c.session.get(SyncKeys.AL_QUIET), "al_quiet set FIRST, before anything else enterUnlocked does")
        // No spine: the socket was never asked to connect at all — read after real time, since
        // a connect would arrive on appScope, not synchronously.
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(400) }
        kotlin.test.assertFalse(c.socket.wantedNow, "the decoy never wants a socket")
    }

    @Test
    fun `a wrong entry stays Locked and records nothing about which slot was tried`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        assertEquals(Route.Locked, c.chatListOrGate())
        // `chatListOrGate()` on its own only moves `lockState` (its own docblock) — the caller
        // (`boot()`) is what also sets `route`, so this mirrors that to give the "must not
        // move" assertion below something real to prove.
        c.routeTo(Route.Locked)

        val result = c.unlock("999999")

        assertIs<AppLockVerifyResult.Wrong>(result)
        assertEquals(LockState.Locked, c.lockState.value, "a wrong entry must never move the state")
        assertEquals(Route.Locked, c.route.value, "and must never move the route either")
    }

    @Test
    fun `a wrong entry counts one strike, and a match of either PIN leaves the count alone`() = runTest {
        for (pin in listOf("111111", "222222")) {
            val c = container()
            c.session.save(token = "t", userId = "u1", deviceId = "d1")
            c.appLock.set("111111")
            c.appLock.setDecoy("222222")
            c.chatListOrGate()

            c.unlock("999999")
            assertEquals("1", c.session.get(SyncKeys.AL_FAIL), "one wrong entry, one strike")
            c.unlock("999999")
            assertIs<AppLockVerifyResult.Matched>(c.unlock(pin))

            assertEquals("2", c.session.get(SyncKeys.AL_FAIL), "a match of $pin does not reset or reduce the count")
        }
    }

    @Test
    fun `four wrong, any unlock, a relock, and one more wrong locks out`() = runTest {
        for (way in listOf("real PIN", "second PIN", "finger set to the second PIN")) {
            val c = container()
            c.session.save(token = "t", userId = "u1", deviceId = "d1")
            c.appLock.set("111111")
            c.appLock.setDecoy("222222")
            if (way.startsWith("finger")) c.appLock.enableFingerprint(AppLockSlot.Decoy)
            c.chatListOrGate()
            repeat(4) { assertIs<AppLockVerifyResult.Wrong>(c.unlock("999999")) }

            when (way) {
                "real PIN" -> c.unlock("111111")

                "second PIN" -> c.unlock("222222")

                else -> (c.appLock.authenticateFingerprint() as chat.skein.data.AppLockFingerprintResult.Matched).let {
                    c.enterUnlocked(it.slot)
                }
            }
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it != LockState.Locked } } }
            c.relock()

            assertIs<AppLockVerifyResult.Wrong>(c.unlock("999999"), "the fifth wrong entry is still an ordinary wrong one ($way)")
            assertIs<AppLockVerifyResult.LockedOut>(c.unlock("111111"), "and the next attempt meets the lockout ($way)")
        }
    }

    @Test
    fun `enterUnlocked is a no-op once the session is already open`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        assertEquals(Route.Locked, c.chatListOrGate())
        c.unlock("111111")
        awaitLockState(c, LockState.Real)

        // A late-arriving decoy match — e.g. a stale fingerprint callback from before the PIN
        // was typed — must never move an already-open REAL session into Decoy.
        c.enterUnlocked(AppLockSlot.Decoy)

        assertEquals(LockState.Real, c.lockState.value, "enterUnlocked must act only from Locked")
        assertEquals(Route.ChatList, c.route.value)
    }
}
