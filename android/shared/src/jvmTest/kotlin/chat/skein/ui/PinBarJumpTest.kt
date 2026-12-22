package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.net.WirePin
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class PinBarJumpTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    /**
     * No `setMain`: the compose test's own main dispatcher runs the screen, and NavHost's
     * lifecycle observers insist on it.
     */
    @AfterTest
    fun close() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `tapping the pin bar pushes no route and emits one jump`() = runComposeUiTest {
        val c = runBlocking { seeded() }
        val vm = screens.open(ConversationViewModel(c, CID))
        lateinit var nav: NavHostController
        setContent {
            Themed {
                nav = rememberNavController()
                NavHost(nav, startDestination = "chat") {
                    composable("chat") { ConversationScreen(vm = vm, onBack = {}) }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("📌").fetchSemanticsNodes().isNotEmpty() }
        val depth = nav.currentBackStack.value.size

        onNodeWithText("📌").performClick()
        waitUntil(timeoutMillis = 5_000) { vm.jump.value != null }

        assertEquals(depth, nav.currentBackStack.value.size, "no route was pushed")
        assertEquals(2L, vm.jump.value?.seq)
        assertEquals(1L, vm.jump.value?.nonce, "exactly one request")
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithText(text: String) = onAllNodes(androidx.compose.ui.test.hasText(text))

    private suspend fun seeded(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.messages.applyServerMessages(
            CID,
            (1..5).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    senderId = "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    body = "line $seq",
                    createdAt = "2026-09-24T10:00:00.000Z",
                    pinned = if (seq == 2) WirePin(by = "peer", at = "2026-09-24T10:01:00.000Z") else null,
                )
            },
        )
        return c
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
    }
}
