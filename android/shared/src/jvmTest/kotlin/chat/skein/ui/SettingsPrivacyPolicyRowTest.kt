package chat.skein.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SettingsPrivacyPolicyRowTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private class FakeUriHandler : UriHandler {
        val opened = mutableListOf<String>()
        override fun openUri(uri: String) {
            opened += uri
        }
    }

    @Test
    fun `tapping the Privacy Policy row hands the given URL to the UriHandler`() = runComposeUiTest {
        val container = AppContainer(TestPlatform()).also { booted += it }
        val vm = screens.open(SettingsViewModel(container))
        val fake = FakeUriHandler()
        val url = "https://skein.example/privacy"

        setContent {
            CompositionLocalProvider(LocalUriHandler provides fake) {
                SettingsScreen(vm = vm, onBack = {}, policyUrl = url)
            }
        }
        waitForIdle()

        onNodeWithText("Privacy Policy").performClick()

        assertEquals(listOf(url), fake.opened, "the row must hand the policy URL it was given to the UriHandler, and nothing else")
    }
}
