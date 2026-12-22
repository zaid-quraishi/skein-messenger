package chat.skein.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ChatListScreenPolicyTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test
    fun `the chat list shows the notice, records nothing for drawing it, and records once on first use`() = runComposeUiTest {
        val bodies = ConcurrentLinkedQueue<String>()
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/me/consent")) {
                (request.body as? TextContent)?.text?.let { bodies += it }
                respond("""{"consent_version":2,"consented_at":"2026-09-22T12:00:00.000Z"}""", HttpStatusCode.OK, json)
            } else {
                respond("""{"conversations":[],"users":[],"removed":[],"badge":0,"policy_version":2}""", HttpStatusCode.OK, json)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.syncEngine.refreshConversations()
        }
        val vm = screens.open(ChatListViewModel(c))
        var onScreen by mutableStateOf(true)

        setContent {
            if (onScreen) {
                ChatListScreen(vm, onOpenConversation = {
                }, onOpenSettings = {}, policyUrl = "https://skein.example/privacy?lang=en")
            }
        }
        waitForIdle()

        onNodeWithText("We've updated our Privacy Policy", useUnmergedTree = true).assertExists()
        Thread.sleep(200)
        assertEquals(0, bodies.size, "drawing the notice is not use of the app, so it records nothing")

        onRoot().performTouchInput {
            down(center)
            up()
        }
        waitUntil(timeoutMillis = 5_000) { bodies.size == 1 }
        assertEquals("""{"version":2}""", bodies.single())

        // The chat list leaves composition when a conversation opens, and comes back.
        onScreen = false
        waitForIdle()
        onScreen = true
        waitForIdle()
        onRoot().performTouchInput {
            down(center)
            up()
        }
        waitForIdle()
        Thread.sleep(200)

        assertEquals(1, bodies.size, "a return to the chat list is not a second agreement")
    }
}
