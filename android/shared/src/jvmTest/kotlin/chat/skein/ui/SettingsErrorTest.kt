package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * One error field, eight pages, and the line that keeps it from following the reader.
 *
 * [SettingsViewModel] serves the hub and its seven sub-pages, so [SettingsUi.error] is one
 * field that `SettingsPage` draws on whichever page is open: a refused unblock on Blocked would
 * otherwise still be on screen under Help's version row, attached to nothing the reader can
 * see. [SettingsViewModel.dismissError] is the answer, called from `SkeinApp`'s
 * `settingsViewModel` — the one place that knows a page was entered.
 */
class SettingsErrorTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun failingContainer(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.InternalServerError) }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return container
    }

    /**
     * A real failure — a refused device list, the same one the hub reports — and then the
     * dismissal a page entry performs. The error must not survive into the next page.
     */
    @Test
    fun `a page entry forgets the failure the previous page reported`() = runTest {
        val vm = screens.open(SettingsViewModel(failingContainer()))

        vm.refresh()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (vm.ui.value.busy) delay(POLL_MS) } }
        assertNotNull(vm.ui.value.error, "the refused read is reported")

        vm.dismissError()

        assertNull(vm.ui.value.error, "and does not follow the reader onto the next page")
    }

    /**
     * Entering a page with nothing to forget must not emit a new state: eight destinations
     * each run this on entry, and a `copy()` that always emitted would recompose every
     * settings page for nothing. The guard is `if (error != null)`, and referential identity
     * is what proves it held — `copy()` with equal contents would still be a different
     * instance and a new emission.
     */
    @Test
    fun `dismissing nothing changes nothing`() = runTest {
        val vm = screens.open(SettingsViewModel(failingContainer()))
        val before = vm.ui.value

        vm.dismissError()

        assertSame(before, vm.ui.value, "no error, no emission")
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
