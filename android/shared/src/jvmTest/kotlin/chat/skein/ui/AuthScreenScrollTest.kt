package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AuthScreenScrollTest {

    private val isVerticallyScrollable = SemanticsMatcher("has a vertical scroll axis range") { node ->
        node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null
    }

    @Test
    fun `AuthScreen is scrollable when it does not fit the available height`() = runComposeUiTest {
        val vm = AuthViewModel(AppContainer(TestPlatform()), deviceName = "jvm-test")

        setContent {
            Box(Modifier.height(200.dp)) {
                AuthScreen(vm, pushToken = null)
            }
        }

        assertTrue(
            onAllNodes(isVerticallyScrollable).fetchSemanticsNodes().isNotEmpty(),
            "no scrollable container was found on AuthScreen squeezed into a short viewport — " +
                "the field, Send button and tagline would clip rather than scroll into view",
        )
    }
}
