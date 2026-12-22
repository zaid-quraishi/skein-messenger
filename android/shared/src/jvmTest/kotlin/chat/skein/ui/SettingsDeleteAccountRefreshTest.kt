package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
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

class SettingsDeleteAccountRefreshTest {

    private val screens = TestScreens()

    /** Held open until the test releases it: the DELETE call parks here, still in flight. */
    private val deleteGate = CompletableDeferred<Unit>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        deleteGate.complete(Unit)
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
    fun `a refresh that lands mid-delete does not re-enable the confirm button`() = runTest {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.method == HttpMethod.Delete) {
                deleteGate.await()
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond("{\"devices\":[]}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        container.write.write {
            container.db.userQueries.upsertUser("me", "asha", "Asha K", null, null, 0L)
        }
        val vm = screens.open(SettingsViewModel(container))

        vm.deleteAccount("asha")
        awaitUntil("the delete to start") { vm.ui.value.deletingAccount }

        vm.refresh()
        awaitUntil("the refresh to finish") { !vm.ui.value.busy }

        assertEquals(
            true,
            vm.ui.value.deletingAccount,
            "a refresh landing mid-delete must not clear deletingAccount — that re-enables the confirm button on a request already in flight",
        )
    }
}
