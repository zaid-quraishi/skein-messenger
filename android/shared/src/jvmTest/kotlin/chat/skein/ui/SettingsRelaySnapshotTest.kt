package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.SyncKeys
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * "Protect my IP in calls" is the one control on Privacy with no server behind it, and
 * [SettingsViewModel.refresh] is the thing most likely to take it away.
 *
 * `refresh()` makes five sequential network reads, each behind a 30 second request timeout, and
 * publishes nothing until the last of them settles.
 */
class SettingsRelaySnapshotTest {

    private val screens = TestScreens()

    /**
     * Completed by the first request `refresh()` makes: the refresh is now inside the network.
     */
    private val reachedNetwork = CompletableDeferred<Unit>()

    /** Held closed until a test opens it; every read parks here first. */
    private val network = CompletableDeferred<Unit>()

    private lateinit var container: AppContainer

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        // Never leave a screen parked on a gate nobody opened: `closeAll` waits for each one.
        network.complete(Unit)
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * Privacy, on a handset whose own store already says the protection is on, and a server
     * that answers every read with a 500 once [network] lets it — the "every server read is
     * dead" the browser's twin names.
     */
    private suspend fun settings(relayOn: Boolean = true): SettingsViewModel {
        val platform = TestPlatform()
        platform.handler = {
            reachedNetwork.complete(Unit)
            network.await()
            respondError(HttpStatusCode.InternalServerError)
        }
        container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        if (relayOn) container.session.put(SyncKeys.FORCE_RELAY_CALLS, "1")
        return screens.open(SettingsViewModel(container))
    }

    private suspend fun awaitIdle(vm: SettingsViewModel) = awaitUntil("the refresh to finish") { !vm.ui.value.busy }

    private suspend fun awaitUntil(what: String, done: () -> Boolean) {
        withContext(Dispatchers.Default) {
            try {
                withTimeout(AWAIT_TIMEOUT_MS) { while (!done()) delay(POLL_MS) }
            } catch (_: TimeoutCancellationException) {
                fail("timed out waiting for $what")
            }
        }
    }

    /**
     * The headline rule, and the one the browser states in the same words: a page whose every
     * server read failed still draws this switch as this device has it. Nothing here is a
     * guess — the value came out of `sync_state`, which cannot fail to answer.
     */
    @Test
    fun `a dead network never resets the switch this device alone owns`() = runTest {
        network.complete(Unit) // every read fails at once; nothing is parked
        val vm = settings()

        vm.refresh()
        awaitIdle(vm)

        assertNotNull(vm.ui.value.error, "the reads really did fail; otherwise this proves nothing")
        assertTrue(
            vm.ui.value.forceRelayCalls,
            "the one control on Privacy with no server behind it must survive the server being gone",
        )
    }

    /**
     * The half that a fast test cannot see. With the reads parked, the switch must ALREADY be
     * on screen — that is the whole of the fix, and it is also the first-open case: until the
     * value is published early, a reader opening Privacy sees `SettingsUi`'s default `false`
     * for as long as the network takes, which is a switch showing a guess about their own
     * device.
     */
    @Test
    fun `the switch reaches the screen before the first network read, not after the last`() = runTest {
        val vm = settings()

        vm.refresh()
        awaitUntil("the refresh to reach the network") { reachedNetwork.isCompleted }

        assertTrue(vm.ui.value.busy, "the refresh is still outstanding; this is the window under test")
        assertTrue(vm.ui.value.forceRelayCalls, "a device preference must not wait behind five network reads")

        network.complete(Unit)
        awaitIdle(vm)

        assertTrue(vm.ui.value.forceRelayCalls, "and the refusal that finally arrived did not take it away")
    }

    /**
     * The clobber, which is the dangerous direction. The user turns the protection OFF while
     * the refresh is still hanging; `setForceRelayCalls` removes the key and publishes at
     * once. When the refresh lands it must leave that alone.
     *
     * The store is asserted beside the screen deliberately: those two disagreeing IS the bug,
     * and the store is the copy that decides the next call — `CallController.relayOnly()`
     * reads it, never this [SettingsUi]. A screen saying ON over a store saying nothing is a
     * promise the call will break.
     */
    @Test
    fun `a flip made while a refresh is outstanding survives it landing`() = runTest {
        val vm = settings()

        vm.refresh()
        awaitUntil("the refresh to reach the network") { reachedNetwork.isCompleted }

        vm.setForceRelayCalls(false)
        awaitUntil("the flip to reach the screen") { !vm.ui.value.forceRelayCalls }

        network.complete(Unit)
        awaitIdle(vm)

        assertFalse(vm.ui.value.forceRelayCalls, "the refresh published a value the user had already changed")
        assertNull(container.session.get(SyncKeys.FORCE_RELAY_CALLS), "the store is the copy the next call reads")
    }

    /**
     * The ARM that IS NOT A COPY, and the reason the other three cases could not see it.
     *
     * `refresh` ends in two places.
     */
    @Test
    fun `a refresh that SUCCEEDS does not reset the switch either`() = runTest {
        val platform = TestPlatform()
        platform.handler = {
            reachedNetwork.complete(Unit)
            respond(
                "{\"devices\":[]}",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        container.session.put(SyncKeys.FORCE_RELAY_CALLS, "1")
        val vm = screens.open(SettingsViewModel(container))

        vm.refresh()
        awaitIdle(vm)

        assertNull(vm.ui.value.error, "this case is only worth anything on the SUCCESS arm")
        assertTrue(
            vm.ui.value.forceRelayCalls,
            "a refresh that worked must not turn off a protection the user chose",
        )
        assertEquals(
            "1",
            container.session.get(SyncKeys.FORCE_RELAY_CALLS),
            "and the store it disagreed with is the one the next call reads",
        )
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
