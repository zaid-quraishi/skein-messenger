package chat.skein.ui

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class PanelReadRecompositionTest {

    /** A focused phone window in portrait, so the height kept is the portrait one. */
    private class Portrait : WindowInfo {
        override val isWindowFocused: Boolean = true
        override val containerSize: IntSize = IntSize(1080, 2400)
    }

    @AfterTest
    fun reset() {
        KeyboardHeight.forget()
    }

    @Test
    fun `a moving keyboard recomposes nothing and its settled height is kept`() = runComposeUiTest {
        val inset = mutableStateOf(0.dp)
        var runs = 0
        setContent {
            CompositionLocalProvider(LocalWindowInfo provides remember { Portrait() }) {
                val focus = remember { FocusRequester() }
                val panel = rememberPanelState(focus, keyboard = { inset.value.roundToPx() })
                SideEffect { runs++ }
                BasicTextField(rememberTextFieldState(), Modifier.focusRequester(focus).then(panel.field))
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        }
        waitForIdle()
        val before = runs
        for (step in listOf<Dp>(40.dp, 120.dp, 210.dp, 270.dp, 300.dp, 300.dp)) {
            inset.value = step
            waitForIdle()
        }
        assertEquals(0, runs - before, "the caller recomposed while the keyboard moved")
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        assertEquals(300.dp, KeyboardHeight.of(landscape = false), "the settled height is kept")
    }
}
