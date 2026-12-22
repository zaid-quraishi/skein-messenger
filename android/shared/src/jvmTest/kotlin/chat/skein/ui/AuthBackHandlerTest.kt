package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.backhandler.LocalCompatNavigationEventDispatcherOwner
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class AuthBackHandlerTest {

    /**
     * [NavigationEventInput]'s dispatch methods are `protected`, exactly so an arbitrary
     * caller cannot complete a back gesture — only an actual input source (a real back key, a
     * swipe recogniser) can. Subclassing is the one way in, and it is the same door a real
     * platform input source uses.
     */
    private class FakeBackInput : NavigationEventInput() {
        fun pressBack() = dispatchOnBackCompleted()
    }

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * Off `runComposeUiTest`'s own coroutine context and onto a real dispatcher — that context
     * drives Compose's frame clock, not wall-clock `delay`, and the background work this waits
     * on (`vm.start()`/`vm.verify()` on `viewModelScope`, a real `Dispatchers.Default`) needs
     * real time to run at all.
     */
    private suspend fun awaitStep(vm: AuthViewModel, step: AuthStep) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (vm.ui.value.step != step || vm.ui.value.busy) delay(5) }
    }

    @Test
    fun `the system back gesture on the Pin step returns to the email step`() = runComposeUiTest {
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                path.endsWith("/auth/start") -> respond("{}", HttpStatusCode.Accepted, json)

                path.endsWith("/auth/verify") ->
                    respond("""{"error":{"code":"pin_required","message":"pin required"}}""", HttpStatusCode.Conflict, json)

                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        val container = AppContainer(platform).also { booted += it }
        val vm = AuthViewModel(container, deviceName = "jvm-test")

        val dispatcher = NavigationEventDispatcher()
        val input = FakeBackInput()
        dispatcher.addInput(input)
        val owner = object : NavigationEventDispatcherOwner {
            override val navigationEventDispatcher: NavigationEventDispatcher = dispatcher
        }

        setContent {
            CompositionLocalProvider(LocalCompatNavigationEventDispatcherOwner provides owner) {
                AuthScreen(vm, pushToken = null)
            }
        }

        vm.start("asha@example.com")
        awaitStep(vm, AuthStep.Code)
        vm.verify(code = "123456", pushToken = null)
        awaitStep(vm, AuthStep.Pin)
        waitForIdle()

        input.pressBack()
        waitForIdle()

        assertEquals(
            AuthStep.Email,
            vm.ui.value.step,
            "the system back gesture on the Pin step must return to Email, not leave the user stranded",
        )
    }

    /**
     * The falsifying control: the SAME gesture on the Email step — where there is nothing to
     * go back to — must do nothing to the auth flow's own state, proving `enabled` really
     * gates the handler rather than it firing unconditionally.
     */
    @Test
    fun `the system back gesture on the Email step does not touch the auth flow`() = runComposeUiTest {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
        val container = AppContainer(platform).also { booted += it }
        val vm = AuthViewModel(container, deviceName = "jvm-test")

        val dispatcher = NavigationEventDispatcher()
        val input = FakeBackInput()
        dispatcher.addInput(input)
        val owner = object : NavigationEventDispatcherOwner {
            override val navigationEventDispatcher: NavigationEventDispatcher = dispatcher
        }

        setContent {
            CompositionLocalProvider(LocalCompatNavigationEventDispatcherOwner provides owner) {
                AuthScreen(vm, pushToken = null)
            }
        }
        waitForIdle()

        input.pressBack()
        waitForIdle()

        assertEquals(AuthStep.Email, vm.ui.value.step, "disabled on Email: there is nothing behind it to go back to")
        assertEquals("", vm.ui.value.email, "a disabled handler must not have run backToEmail() and touched state")
    }
}
