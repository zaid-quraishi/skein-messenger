package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.fail

class SettingsDeleteAccountScopeTest {

    private val screens = TestScreens()
    private val deleteGate = CompletableDeferred<Unit>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        deleteGate.complete(Unit)
        Dispatchers.resetMain()
    }

    private suspend fun awaitUntil(what: String, done: () -> Boolean) {
        withContext(Dispatchers.Default) {
            try {
                withTimeout(10_000) { while (!done()) delay(10) }
            } catch (_: TimeoutCancellationException) {
                fail("timed out waiting for $what")
            }
        }
    }

    @Test
    fun `leaving Settings while a delete is in flight does not abandon the request`() = runTest {
        var deleteReached = false
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.method == HttpMethod.Delete) {
                deleteReached = true
                deleteGate.await()
                respond("", HttpStatusCode.NoContent)
            } else {
                respond("{\"devices\":[]}")
            }
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        val vm = screens.open(SettingsViewModel(container))

        vm.deleteAccount("asha")
        awaitUntil("the delete request to reach the network") { deleteReached }

        screens.closeAll()

        deleteGate.complete(Unit)
        awaitUntil("the session to end") { container.session.peek() == null }

        assertNull(
            container.session.peek(),
            "the DELETE must be allowed to finish and end the session even though the screen that started it is gone",
        )
    }
}
