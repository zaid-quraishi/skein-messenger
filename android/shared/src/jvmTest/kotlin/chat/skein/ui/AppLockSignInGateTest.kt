package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockSignInGateTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val watchers = CoroutineScope(SupervisorJob())

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        watchers.cancel()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private val verifyResponse = """
        {"token":"tok2",
         "device":{"id":"d1","name":"jvm","platform":"android","current":true},
         "user":{"id":"7","username":"asha","display_name":"Asha","avatar_url":null,"about":null}}
    """.trimIndent()

    private fun container(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/auth/verify")) {
                respond(verifyResponse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        return AppContainer(platform).also { booted += it }
    }

    @Test
    fun `the same user signing back in after a 401 never passes through the chat list`() = runTest {
        val c = container()
        c.session.save(token = "tok", userId = "7", deviceId = "d1")
        c.appLock.set("111111")
        c.session.clear() // a 401: the credential goes, the lock keys and the messages stay
        c.routeTo(Route.Auth)

        // Unconfined, so every value the route takes is seen as it is set, not conflated away.
        val history = ConcurrentLinkedQueue<Route>()
        watchers.launch(Dispatchers.Unconfined) { c.route.collect { history += it } }

        val vm = screens.open(AuthViewModel(c, deviceName = "jvm"))
        vm.verify(code = "123456", pushToken = null)
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (c.route.value != Route.Locked) delay(5) } }

        assertFalse(Route.ChatList in history, "the real chat list must never be routed to over an armed lock: $history")
        assertEquals(LockState.Locked, c.lockState.value)
    }

    @Test
    fun `a sign-in with no lock lands on the chat list exactly as before, with nothing armed`() = runTest {
        val c = container()
        c.routeTo(Route.Auth)
        val history = ConcurrentLinkedQueue<Route>()
        watchers.launch(Dispatchers.Unconfined) { c.route.collect { history += it } }

        val vm = screens.open(AuthViewModel(c, deviceName = "jvm"))
        vm.verify(code = "123456", pushToken = null)
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (c.route.value != Route.ChatList) delay(5) } }

        assertEquals(LockState.Off, c.lockState.value)
        assertFalse(Route.Locked in history, "no lock screen for an account that never armed one: $history")
        assertFalse(c.appLock.isArmed())
        assertEquals(null, c.session.get(chat.skein.data.SyncKeys.AL_SALT), "no al_* key written")
        assertFalse(c.platform.appLockMarker.exists(), "and no splash marker")
    }

    @Test
    fun `a sign-up lands on the chat list exactly as before, with nothing armed`() = runTest {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/auth/profile")) {
                respond(
                    """{"user":{"id":"7","username":"asha","display_name":"Asha","avatar_url":null,"about":null}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "tok", userId = "", deviceId = "d1")
        c.routeTo(Route.Auth)
        val history = ConcurrentLinkedQueue<Route>()
        watchers.launch(Dispatchers.Unconfined) { c.route.collect { history += it } }

        val vm = screens.open(AuthViewModel(c, deviceName = "jvm"))
        vm.completeProfile("asha", "Asha")
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { while (c.route.value != Route.ChatList) delay(5) } }

        assertEquals(LockState.Off, c.lockState.value)
        assertFalse(Route.Locked in history, "no lock screen for a brand-new account: $history")
        assertFalse(c.appLock.isArmed())
        assertEquals(null, c.session.get(chat.skein.data.SyncKeys.AL_SALT), "no al_* key written")
        assertFalse(c.platform.appLockMarker.exists(), "and no splash marker")
    }

    @Test
    fun `signedIn admits links only for the chat list of an unlocked session`() {
        assertTrue(signedIn(Route.ChatList, LockState.Off), "an account with no lock at all must keep every link working")
        assertTrue(signedIn(Route.ChatList, LockState.Real))
        assertFalse(signedIn(Route.ChatList, LockState.Locked), "a chat list under the lock screen is not signed in")
        assertFalse(signedIn(Route.ChatList, LockState.Decoy), "belt and braces: even a mis-routed decoy claims nothing")
        assertFalse(signedIn(Route.Decoy("s1"), LockState.Decoy))
        assertFalse(signedIn(Route.Locked, LockState.Locked))
    }
}
