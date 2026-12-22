package chat.skein

import chat.skein.data.SyncKeys
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockSessionEndTest {

    private val booted = mutableListOf<AppContainer>()
    private val sent = ConcurrentLinkedQueue<String>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            if (request.method ==
                HttpMethod.Delete
            ) {
                respond("", HttpStatusCode.NoContent)
            } else {
                respondError(HttpStatusCode.InternalServerError)
            }
        }
        return AppContainer(platform).also { booted += it }
    }

    private suspend fun awaitLockState(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == expected } } }

    @Test
    fun `a cold decoy that signs out leaves LockState Off, so the next sign-in is online`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.boot()
        assertEquals(Route.Locked, c.route.value)
        c.unlock("222222")
        awaitLockState(c, LockState.Decoy)

        // Decoy Settings > Sign out: the real sign-out, revoke admitted, then endSession. On a
        // real dispatcher: signOut bounds the revoke with a timeout, which runTest's virtual
        // clock would fire before the mock engine ever answered.
        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertEquals(LockState.Off, c.lockState.value, "the session is gone, and with it the decoy — nothing is armed any more")
        assertTrue("DELETE /api/v1/devices/d1" in sent, "the own-device revoke must have been admitted: $sent")

        c.session.save(token = "t2", userId = "u1", deviceId = "d2")
        assertEquals(Route.ChatList, c.chatListOrGate())
        assertEquals(LockState.Off, c.lockState.value)
        sent.clear()
        runCatching { c.api.devices() }
        assertTrue("GET /api/v1/devices" in sent, "a fresh real session must reach the network, not the decoy guard: $sent")
    }

    @Test
    fun `Forgot PIN from a cold Locked leaves LockState Off`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.boot()
        assertEquals(LockState.Locked, c.lockState.value)

        c.devices.signOut() // "Forgot PIN?" runs exactly this

        assertEquals(LockState.Off, c.lockState.value, "no keys survive the wipe, so nothing can be Locked")
    }

    @Test
    fun `Forgot PIN from a cold Locked forgets what the session left in memory and in the shade`() = runTest {
        val platform = TestPlatform()
        platform.handler = { request ->
            when {
                request.method == HttpMethod.Delete -> respond("", HttpStatusCode.NoContent)

                request.url.encodedPath.endsWith("/stories") -> respond(
                    """{"mine":[],"peers":[]}""",
                    HttpStatusCode.OK,
                    io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, io.ktor.http.ContentType.Application.Json.toString()),
                )

                else -> respondError(HttpStatusCode.InternalServerError)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        var cleared = 0
        c.notifier = object : chat.skein.platform.Notifier {
            override suspend fun postFor(conversationId: String) = Unit
            override suspend fun clear(conversationIds: Collection<String>) = Unit
            override fun clearAll() {
                cleared += 1
            }
            override fun enterConversation(conversationId: String): Any = Unit
            override fun leaveConversation(token: Any) = Unit
        }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.boot()
        assertEquals(LockState.Locked, c.lockState.value)
        c.stories.refresh() // a chat list composed under the overlay; Locked admits it
        assertTrue(c.stories.snapshot.value != null, "seed check: the owner's stories are in memory")

        withContext(Dispatchers.Default) { c.forgotPin() }

        withContext(Dispatchers.Default) {
            withTimeout(2.seconds) { while (c.stories.snapshot.value != null || cleared == 0) kotlinx.coroutines.delay(5) }
        }
        assertNull(c.stories.snapshot.value, "the next account must not see the owner's story strip")
        assertEquals(1, cleared, "and the owner's notifications leave the shade")
    }

    @Test
    fun `a 401 during Real drops to Locked and the same user signing in again is gated`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.chatListOrGate()
        c.unlock("111111")
        awaitLockState(c, LockState.Real)

        c.session.clear() // what every 401 handler calls

        awaitLockState(c, LockState.Locked)
        c.session.save(token = "t2", userId = "u1", deviceId = "d1")
        assertEquals(Route.Locked, c.chatListOrGate(), "the keys survived the 401, so the same user must type the PIN")
    }

    @Test
    fun `a different account signing in after a 401 lands Off with no keys, no al_bio and no marker`() = runTest {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.InternalServerError) } }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "alice", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.enableFingerprint(chat.skein.data.AppLockSlot.Real)
        c.boot()
        assertEquals(LockState.Locked, c.lockState.value)
        c.session.clear() // a 401 while Locked (an FCM wake): keys kept, state stays Locked
        assertTrue(platform.appLockMarker.exists(), "the marker is kept by clear(), like the hashes it hints at")
        assertTrue(platform.appLockBiometric.keyExists(), "and so is the fingerprint key")

        c.session.save(token = "t2", userId = "bob", deviceId = "d2") // save() wipes alice

        assertEquals(LockState.Off, c.lockState.value, "bob's session must not inherit alice's Locked")
        assertEquals(Route.ChatList, c.chatListOrGate())
        assertFalse(c.appLock.isArmed())
        assertNull(c.session.get(SyncKeys.AL_BIO))
        assertFalse(platform.appLockMarker.exists(), "the splash marker must go with alice's keys")
        assertFalse(platform.appLockBiometric.keyExists(), "and so must the Keystore key")
    }
}
