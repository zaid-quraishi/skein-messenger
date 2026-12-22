package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A count is a claim, and this file is about the moments the phone may not make one.
 *
 * The hub's row read "Linked devices (0)" for the first frames of every visit and for the whole
 * of an offline one, because [SettingsUi.devices] started as `emptyList()` and a failed read
 * left it that way. Zero is the one answer that row can never legitimately give — the handset
 * drawing it is a linked device — so the client was displaying a number it knew to be false.
 * Privacy's "Blocked contacts (N)" had the same shape over the local mirror.
 */
class SettingsCountTest {

    /** Ended rather than dropped — see [TestScreens] for what dropping a ViewModel costs. */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * `refresh()` sets `busy` synchronously before it launches, so this cannot miss the load.
     */
    private suspend fun awaitIdle(vm: SettingsViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.ui.value.busy) delay(POLL_MS) }
    }

    /** A signed-in container whose `GET /devices` answers however the case wants it to. */
    private suspend fun harness(devices: MockAnswer): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            // Everything else — the presence, receipts and PIN reads, and the block refresh —
            // is left unimplemented on purpose: each is caught where it is called, and a case
            // about the device count should not depend on any of them answering.
            if (request.url.encodedPath.endsWith("/devices")) {
                when (devices) {
                    MockAnswer.Refused -> respondError(HttpStatusCode.InternalServerError)

                    MockAnswer.Two -> respond(
                        TWO_DEVICES,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return container
    }

    private enum class MockAnswer { Refused, Two }

    /** The first frame of every visit: nothing has been read, so the row says nothing. */
    @Test
    fun `the hub has no device count before the list has loaded`() = runTest {
        val container = harness(MockAnswer.Two)

        val vm = screens.open(SettingsViewModel(container))

        assertNull(vm.ui.value.devices, "null is 'not read yet' — an empty list would be the claim 'no devices'")
    }

    /**
     * The offline visit, and the case that made this a bug rather than a nicety: a read that
     * failed must not leave a number behind, and must not resurrect the last one either.
     */
    @Test
    fun `a refused device read leaves the row with no count`() = runTest {
        val container = harness(MockAnswer.Refused)
        val vm = screens.open(SettingsViewModel(container))

        vm.refresh()
        awaitIdle(vm)

        assertNull(vm.ui.value.devices, "a list that could not be read is a list this device does not know")
        assertNotNull(vm.ui.value.error, "and the failure is said out loud rather than drawn as a zero")
    }

    /** The working path, so the fix is a *delayed* count and not a deleted one. */
    @Test
    fun `a read that answers fills the count`() = runTest {
        val container = harness(MockAnswer.Two)
        val vm = screens.open(SettingsViewModel(container))

        vm.refresh()
        awaitIdle(vm)

        assertEquals(2, vm.ui.value.devices?.size, "the row says (2) once there is something to say")
        assertNull(vm.ui.value.error)
    }

    /**
     * Privacy's blocked count, the same rule over the local mirror: null first, then the
     * mirror's own answer. The empty list that follows is a fact — "nobody" — and the row may
     * print `(0)` from it; the null before it is not, and the row prints nothing.
     */
    @Test
    fun `the blocked list is null until the mirror answers, then empty`() = runTest {
        val container = harness(MockAnswer.Two)
        val vm = screens.open(SettingsViewModel(container))

        // Read before anything collects: the query starts with the first collector, and a
        // StateFlow may skip the null for one that arrives after the answer.
        assertNull(vm.blocked.value, "before the query returns, the count row has nothing to print")
        assertEquals(emptyList(), vm.blocked.first { it != null }, "and then the store answers, and (0) is true")
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L

        /** Two rows, one of them this handset — the shape `GET /devices` answers. */
        val TWO_DEVICES = """
            {"devices":[{"id":"d1","name":"Pixel 8","platform":"android","current":true},
                        {"id":"d2","name":"Chrome","platform":"web","current":false}]}
        """.trimIndent()
    }
}
