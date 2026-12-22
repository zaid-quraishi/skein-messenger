package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class HeadingSemanticsTest {

    @Test
    fun `a welcome page's title is a heading`() = runComposeUiTest {
        setContent { WelcomeScreen(onDone = {}) }

        onNodeWithText("Find anything you have ever said").assert(isHeading())
    }
}
