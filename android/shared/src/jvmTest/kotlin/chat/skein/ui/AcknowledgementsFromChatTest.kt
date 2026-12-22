package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import chat.skein.AppContainer
import chat.skein.Route
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class AcknowledgementsFromChatTest {

    private val booted = mutableListOf<AppContainer>()
    private val stores = mutableListOf<ViewModelStore>()

    @AfterTest
    fun cleanup() {
        stores.forEach { it.clear() }
        booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `Acknowledgements opens from a chat, with no Settings under it`() = runComposeUiTest {
        val c = runBlocking {
            val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.ServiceUnavailable) } }
            AppContainer(platform).also {
                booted += it
                it.session.save(token = "t", userId = "me", deviceId = "d1")
                it.routeTo(Route.ChatList)
            }
        }
        val store = ViewModelStore().also { stores += it }
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = store
        }
        var nav: NavHostController? = null
        setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                SkeinApp(c, deviceName = "jvm", navController = rememberNavController().also { nav = it })
            }
        }
        waitForIdle()
        runOnIdle { nav!!.navigate(ConversationRoute("c1")) }
        waitForIdle()
        runOnIdle { nav!!.navigate(AcknowledgementsRoute) }

        waitUntil("the Acknowledgements page shows", 5_000) {
            onAllNodesWithText("Acknowledgements").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
