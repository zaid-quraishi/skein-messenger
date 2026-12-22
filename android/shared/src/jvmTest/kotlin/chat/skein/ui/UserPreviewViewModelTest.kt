package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.UserLookup
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The profile preview's three answers. */
class UserPreviewViewModelTest {

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() = Dispatchers.resetMain()

    private fun harness(status: HttpStatusCode, body: String? = null): AppContainer {
        val platform = TestPlatform()
        platform.handler = { _ ->
            if (body == null) {
                respondError(status)
            } else {
                respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            }
        }
        return AppContainer(platform)
    }

    /**
     * The screen never shows a half-loaded profile, so every case waits for the answer itself.
     *
     * `withContext(Dispatchers.Default)` around the wait, and it is load-bearing: `runTest`'s
     * scheduler runs on VIRTUAL time, so a `withTimeout` left on it fires the instant the test
     * coroutine idles — which is exactly while the ViewModel and Ktor are doing the real work
     * on real dispatchers. On a real clock the wait means what it says.
     */
    private suspend fun UserPreviewViewModel.settled(): UserPreviewUi =
        withContext(Dispatchers.Default) { withTimeout(SETTLE_MS) { ui.first { !it.loading } } }

    @Test
    fun `a found handle renders the profile`() = runTest {
        val container = harness(HttpStatusCode.OK, """{"user":{"id":"u1","username":"asha","display_name":"Asha"}}""")

        val settled = UserPreviewViewModel(container, "asha").settled()

        assertEquals("Asha", settled.user?.displayName)
        assertFalse(settled.missing)
        assertFalse(settled.unreachable)
    }

    /**
     * The endpoint's own refusal, and the only thing that may render "No one by that name".
     */
    @Test
    fun `a 404 is the one answer that means missing`() = runTest {
        val settled = UserPreviewViewModel(harness(HttpStatusCode.NotFound), "asha").settled()

        assertTrue(settled.missing, "the endpoint's 404 is what `missing` means")
        assertFalse(settled.unreachable)
    }

    @Test
    fun `a server that cannot be reached is not a person who does not exist`() = runTest {
        val unanswered = listOf(
            HttpStatusCode.InternalServerError,
            HttpStatusCode.ServiceUnavailable,
            HttpStatusCode.TooManyRequests,
        )
        for (status in unanswered) {
            val settled = UserPreviewViewModel(harness(status), "asha").settled()

            assertTrue(settled.unreachable, "$status must be unreachable")
            assertFalse(settled.missing, "$status must NOT be reported as no such person")
            assertFalse(settled.loading, "$status must settle rather than spin forever")
        }
    }

    /**
     * Retry is offered because it is worth offering: the second attempt is a real second ask.
     */
    @Test
    fun `retry re-asks and can succeed`() = runTest {
        val platform = TestPlatform()
        var attempts = 0
        platform.handler = { _ ->
            attempts++
            if (attempts == 1) {
                respondError(HttpStatusCode.ServiceUnavailable)
            } else {
                respond(
                    """{"user":{"id":"u1","username":"asha","display_name":"Asha"}}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }
        val vm = UserPreviewViewModel(AppContainer(platform), "asha")
        assertTrue(vm.settled().unreachable)

        vm.retry()
        val settled = withContext(Dispatchers.Default) {
            withTimeout(SETTLE_MS) { vm.ui.first { !it.loading && it.user != null } }
        }

        assertEquals("Asha", settled.user?.displayName)
        assertEquals(2, attempts)
    }

    /**
     * The lenient face is deliberately unchanged: the member picker's search box asks *is
     * there a row to show?*, and every reason for "no" reads the same in an empty list.
     */
    @Test
    fun `findByUsername stays nullable for the search box`() = runTest {
        val container = harness(HttpStatusCode.ServiceUnavailable)

        assertEquals(null, container.users.findByUsername("asha"))
        assertEquals(UserLookup.Unreachable, container.users.lookup("asha"))
    }

    private companion object {
        /** Real dispatchers and a real mock engine: generous, and only ever hit by a hang. */
        const val SETTLE_MS = 10_000L
    }
}
