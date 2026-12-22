package chat.skein

import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockBootGateTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    @Test
    fun `armed and locked, a cold boot lands on Route Locked and starts neither the socket nor the sender`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")

        c.boot()

        assertEquals(Route.Locked, c.route.value)
        assertEquals(LockState.Locked, c.lockState.value)
        // resumeSpine() — the only caller of both — never ran, so neither the scheduler nor
        // the socket was ever touched at all (not merely "left disconnected", never asked).
        val scheduler = (c.platform as TestPlatform).outboxScheduler
        assertEquals(0, scheduler.ensureCalls, "the outbox scheduler must never have been reached")
        assertEquals(0, scheduler.cancelCalls, "not even the 'nothing queued, cancel' branch — resumeSpine() itself never ran")
        assertEquals(chat.skein.net.SocketState.Disconnected, c.socket.state.value, "the socket was never asked to connect")
    }

    @Test
    fun `not armed, a cold boot lands on Route ChatList exactly as before this phase`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        // No appLock.set() at all — sign-up and sign-in are byte-for-byte unchanged.

        c.boot()

        assertEquals(Route.ChatList, c.route.value)
        assertEquals(LockState.Off, c.lockState.value)
    }

    @Test
    fun `no session at all, the lock is never even consulted`() = runTest {
        val c = container()
        // Never signed in, and never armed either — chatListOrGate() must not run at all.

        c.boot()

        assertTrue(
            c.route.value == Route.Welcome || c.route.value == Route.Auth,
            "boot()'s own (a₀): the introduction or the sign-in field, nothing about a lock",
        )
        assertEquals(LockState.Off, c.lockState.value, "the gate was never reached, so lockState never moved off its starting value")
    }

    @Test
    fun `chatListOrGate on its own returns Locked when armed and not already Real, and ChatList otherwise`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")

        assertEquals(Route.Locked, c.chatListOrGate(), "armed, in-memory state starts Off — not Real — so the gate fires")
        assertEquals(LockState.Locked, c.lockState.value, "chatListOrGate itself drops lockState to Locked as it returns the gate")

        c.enterUnlocked(chat.skein.data.AppLockSlot.Real)
        assertEquals(Route.ChatList, c.chatListOrGate(), "already Real must not be walked back through the gate")
    }
}
