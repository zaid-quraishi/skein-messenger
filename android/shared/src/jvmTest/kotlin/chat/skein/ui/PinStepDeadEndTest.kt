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
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PinStepDeadEndTest {

    private suspend fun awaitStep(vm: AuthViewModel, step: AuthStep) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (vm.ui.value.step != step || vm.ui.value.busy) delay(5) }
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String, status: HttpStatusCode) = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    @Test
    fun `an expired kept code on the PIN step returns to the code step rather than a dead end`() = runTest {
        Dispatchers.setMain(Dispatchers.Default)
        var verifyCalls = 0
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/auth/start") -> json("{}", HttpStatusCode.Accepted)

                path.endsWith("/auth/verify") -> {
                    verifyCalls++
                    if (verifyCalls == 1) {
                        // The first attempt: the emailed code is good, the account has a PIN.
                        json("""{"error":{"code":"pin_required","message":"pin required"}}""", HttpStatusCode.Conflict)
                    } else {
                        // The second: the KEPT code has since expired.
                        json("""{"error":{"code":"invalid_code","message":"code expired"}}""", HttpStatusCode.UnprocessableEntity)
                    }
                }

                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val container = AppContainer(platform)
        val vm = AuthViewModel(container, deviceName = "Pixel 8")

        vm.start("asha@example.com")
        awaitStep(vm, AuthStep.Code)

        vm.verify(code = "123456", pushToken = null)
        awaitStep(vm, AuthStep.Pin)
        assertEquals("123456", vm.ui.value.pendingCode, "the code step's own value is kept for the resubmission")

        vm.verify(code = vm.ui.value.pendingCode, pushToken = null, pin = "000000")

        withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (vm.ui.value.busy) delay(5) }
        }
        assertEquals(
            AuthStep.Code,
            vm.ui.value.step,
            "an expired kept code must return to the code step, not strand the user on Pin with no visible change",
        )
    }
}
