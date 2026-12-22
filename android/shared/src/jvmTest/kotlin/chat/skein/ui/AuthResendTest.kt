package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two ways out of the code step, and the cooldown that keeps the first of them honest.
 *
 * The emailed code is the only way into this product, and at first the code screen had no
 * next action at all if it never arrived — no resend, and nothing that returned to the address
 * field. The only move left was to force-quit, which loses the address. So the thing under test
 * is not a button; it is that the screen has an exit.
 */
class AuthResendTest {

    private val requests = ConcurrentLinkedQueue<String>()

    private fun harness(status: HttpStatusCode = HttpStatusCode.Accepted): Pair<AppContainer, TestPlatform> {
        requests.clear()
        val platform = TestPlatform()
        platform.handler = { request ->
            requests += request.url.encodedPath
            respond(
                content = if (status.value < 300) "{}" else """{"error":{"code":"server_error","message":"nope"}}""",
                status = status,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return AppContainer(platform) to platform
    }

    private fun starts() = requests.count { it.endsWith("/auth/start") }

    /** Poll until the ViewModel has applied the response, or fail loudly rather than flake. */
    private suspend fun settle(vm: AuthViewModel) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (vm.ui.value.busy) delay(5) }
    }

    /** Real-time wait for a count to be reached, for the same reason [settle] needs one. */
    private suspend fun awaitStarts(n: Int) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (starts() < n) delay(5) }
    }

    /** A real pause, long enough for a request that must NOT happen to have not happened. */
    private suspend fun quietFor(ms: Long) = withContext(Dispatchers.Default) { delay(ms) }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `a second code cannot be asked for inside the minute the server allows`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, platform) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)
        assertEquals(1, starts(), "the first request is the one the user asked for")
        assertEquals(AuthStep.Code, vm.ui.value.step)
        assertTrue(
            vm.ui.value.resendIn(platform.clock.nowMillis()) > 0,
            "the remaining wait is shown, because a bare disabled button reads as a broken app",
        )

        // 59 seconds in: still inside `Limit::perMinute(1)`.
        platform.clock.advanceBy(59_000)
        vm.resend()
        quietFor(150)
        assertEquals(1, starts(), "resend inside the cooldown must send NOTHING, not a 429")
    }

    @Test
    fun `once the cooldown expires another code is issued`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, platform) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)

        platform.clock.advanceBy(60_000)
        assertEquals(0, vm.ui.value.resendIn(platform.clock.nowMillis()), "the button comes back")

        vm.resend()
        awaitStarts(2)
        settle(vm)
        assertEquals("asha@example.com", vm.ui.value.email, "the second code goes to the same address")
        assertEquals(AuthStep.Code, vm.ui.value.step, "resending does not move the user")
    }

    @Test
    fun `resending re-arms the cooldown rather than leaving the next press unguarded`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, platform) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)
        platform.clock.advanceBy(60_000)
        vm.resend()
        awaitStarts(2)
        settle(vm)

        assertTrue(
            vm.ui.value.resendIn(platform.clock.nowMillis()) > 0,
            "the second send starts its own minute",
        )
        vm.resend()
        quietFor(150)
        assertEquals(2, starts(), "a third press inside the new cooldown sends nothing")
    }

    /**
     * A send the server REFUSED did not spend the minute, so it must not arm the cooldown.
     * Otherwise a transient failure strands somebody behind a countdown for a code that was
     * never issued — the opposite of what this feature exists for.
     */
    @Test
    fun `a refused send leaves the button live`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, platform) = harness(HttpStatusCode.InternalServerError)
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)

        assertEquals(AuthStep.Email, vm.ui.value.step, "a refusal does not advance the flow")
        assertEquals(
            0,
            vm.ui.value.resendIn(platform.clock.nowMillis()),
            "and does not arm a cooldown it did not spend",
        )
    }

    @Test
    fun `going back to the address keeps it, and a corrected address can be sent to`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, platform) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@exmaple.com")
        settle(vm)
        assertEquals(AuthStep.Code, vm.ui.value.step)

        vm.backToEmail()
        assertEquals(AuthStep.Email, vm.ui.value.step, "the address field is reachable again")
        assertEquals("asha@exmaple.com", vm.ui.value.email, "the typo is kept so it can be corrected")

        platform.clock.advanceBy(60_000)
        vm.start("asha@example.com")
        settle(vm)
        assertEquals(2, starts())
        assertEquals("asha@example.com", vm.ui.value.email)
        assertEquals(AuthStep.Code, vm.ui.value.step)
    }

    @Test
    fun `an empty address cannot be resent to`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, _) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.resend()
        quietFor(150)
        assertEquals(0, starts(), "nothing to resend to before an address has been given")
    }

    @Test
    fun `changing email back to the same address within the cooldown does not re-send`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, _) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)
        assertEquals(1, starts())

        vm.backToEmail()
        vm.start("asha@example.com") // the SAME address, well inside the minute
        quietFor(150)

        assertEquals(1, starts(), "the same address inside the cooldown must not spend a second request")
        assertEquals(AuthStep.Code, vm.ui.value.step, "the user still lands back on the code step they were already on")
    }

    /**
     * The falsifying control: a DIFFERENT address is not the same request, and must still send
     * immediately regardless of the first address's cooldown.
     */
    @Test
    fun `changing to a genuinely different address still sends at once`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        val (container, _) = harness()
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        settle(vm)
        vm.backToEmail()

        vm.start("ravi@example.com")
        settle(vm)

        assertEquals(2, starts(), "a different address is a different request, cooldown or not")
        assertEquals("ravi@example.com", vm.ui.value.email)
        assertEquals(AuthStep.Code, vm.ui.value.step)
    }
}
