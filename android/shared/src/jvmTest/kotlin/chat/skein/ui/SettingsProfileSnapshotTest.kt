package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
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
import kotlin.test.assertEquals
import kotlin.test.fail

class SettingsProfileSnapshotTest {

    private val screens = TestScreens()
    private val reachedNetwork = CompletableDeferred<Unit>()
    private val network = CompletableDeferred<Unit>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        network.complete(Unit)
        screens.closeAll()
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
    fun `the profile fields reach the screen before the first network read`() = runTest {
        val platform = TestPlatform()
        platform.handler = {
            reachedNetwork.complete(Unit)
            network.await()
            respondError(HttpStatusCode.InternalServerError)
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        container.write.write {
            container.db.userQueries.upsertUser("me", "asha", "Asha K", null, "hello", 0L)
        }
        val vm = screens.open(SettingsViewModel(container))

        vm.refresh()
        awaitUntil("the refresh to reach the network") { reachedNetwork.isCompleted }

        assertEquals(true, vm.ui.value.busy, "the refresh is still outstanding; this is the window under test")
        assertEquals(
            "asha",
            vm.ui.value.username,
            "the username is a LOCAL read, ahead of the five network reads, and must not wait behind them " +
                "(this is what leaves Delete account's confirm gate open on an empty field)",
        )
        assertEquals("Asha K", vm.ui.value.displayName)
        assertEquals("hello", vm.ui.value.about)
    }
}
