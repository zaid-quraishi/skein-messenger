package chat.skein

import chat.skein.data.AppLockSlot
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockChatLockTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    /** A device prompt that stays open until answered or cancelled, and counts its calls. */
    private class HeldDeviceAuth : DeviceAuth {
        var calls = 0
        var answer = CompletableDeferred<Boolean>()
        override val available: Boolean = true

        override suspend fun authenticate(): Boolean {
            calls += 1
            return answer.await()
        }
    }

    private class ChatLockPlatform(val deviceAuthFake: HeldDeviceAuth = HeldDeviceAuth()) : TestPlatform() {
        override val deviceAuth: DeviceAuth get() = deviceAuthFake
    }

    private suspend fun realSession(platform: ChatLockPlatform): AppContainer {
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.enableFingerprint(AppLockSlot.Real)
        c.chatLockOrGateToReal()
        return c
    }

    private suspend fun AppContainer.chatLockOrGateToReal() {
        chatListOrGate()
        unlock("111111")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { lockState.first { it == LockState.Real } } }
    }

    @Test
    fun `a chat-lock prompt in flight when the app relocks is cancelled and answers false`() = runTest {
        val platform = ChatLockPlatform()
        val c = realSession(platform)

        val answer = withContext(Dispatchers.Default) {
            val prompt = async { c.chatLock.authenticate() } // the Locked-chats surface asked
            while (platform.deviceAuthFake.calls == 0) delay(5)
            c.onBackgrounded() // Immediately: the relock
            withTimeout(10.seconds) { prompt.await() }
        }

        assertEquals(LockState.Locked, c.lockState.value)
        assertFalse(answer, "the locked list stays closed — the credential can no longer unlock it under the lock screen")
    }

    @Test
    fun `after a finger-opened real session, the locked chats still ask for their own device authentication`() = runTest {
        val platform = ChatLockPlatform()
        val c = realSession(platform)
        c.relock()
        c.enterUnlocked(AppLockSlot.Real) // what a matched finger resolves to
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == LockState.Real } } }
        platform.deviceAuthFake.answer.complete(true)

        assertTrue(c.chatLock.authenticate())
        assertEquals(1, platform.deviceAuthFake.calls, "an app-lock finger never stands in for chat-lock's prompt")
    }

    @Test
    fun `an invalidated app-lock key leaves chat-lock alone`() = runTest {
        val platform = ChatLockPlatform()
        val c = realSession(platform)
        platform.appLockBiometric.invalidate()

        c.appLock.probeFingerprint()
        platform.deviceAuthFake.answer.complete(true)

        assertTrue(c.chatLock.authenticate(), "chat-lock has no key to invalidate")
    }

    @Test
    fun `the App lock page's enable prompt in flight when the app relocks is cancelled, al_bio as it was`() = runTest {
        val platform = ChatLockPlatform()
        val c = realSession(platform)
        platform.appLockBiometric.hold = CompletableDeferred()

        c.relock()

        assertTrue(platform.appLockBiometric.cancelCalls > 0, "relock cancels the seam's prompt")
        assertEquals(AppLockSlot.Real, c.appLock.fingerprintTarget(), "and leaves fingerprint unlock as it was")
    }
}
