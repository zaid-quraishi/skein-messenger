package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PanelSwapFrameTest {

    private var ime by mutableStateOf(0.dp)
    private var tick by mutableStateOf(0)
    private val steps = ArrayDeque<Dp>()
    private lateinit var panel: PanelState
    private lateinit var window: FocusWindow
    private lateinit var focusManager: FocusManager

    /**
     * The activity window's focus, which a system prompt over the app (the PIN pad) takes, and
     * its size, which a rotation turns.
     */
    private class FocusWindow(private val real: WindowInfo) : WindowInfo {
        var focused by mutableStateOf(true)
        var size by mutableStateOf<IntSize?>(null)
        override val isWindowFocused: Boolean get() = focused
        override val containerSize: IntSize get() = size ?: real.containerSize
    }

    @AfterTest
    fun reset() {
        KeyboardHeight.forget()
    }

    private fun ComposeUiTest.screen() {
        setContent {
            val real = LocalWindowInfo.current
            window = remember { FocusWindow(real) }
            CompositionLocalProvider(LocalWindowInfo provides window) { Screen() }
        }
    }

    @Composable
    private fun Screen() {
        focusManager = LocalFocusManager.current
        val focus = remember { FocusRequester() }
        panel = rememberPanelState(focus, keyboard = { ime.roundToPx() })
        // The user tapped the chat's message field: the keyboard these tests move is its
        // keyboard.
        LaunchedEffect(Unit) { focus.requestFocus() }
        Column(Modifier.fillMaxSize()) {
            // The platform's insets animation: one step a frame, between recomposition and
            // layout.
            Box(
                Modifier.layout { measurable, constraints ->
                    if (tick >= 0) steps.removeFirstOrNull()?.let { ime = it }
                    val placeable = measurable.measure(constraints.copy(minHeight = 0))
                    layout(placeable.width, 0) { placeable.place(0, 0) }
                },
            )
            Box(Modifier.weight(1f))
            Box(Modifier.fillMaxWidth().height(56.dp).testTag(COMPOSER)) {
                BasicTextField(rememberTextFieldState(), Modifier.focusRequester(focus).then(panel.field))
            }
            PanelSlot(panel, keyboard = { ime.roundToPx() }) { Box(Modifier.fillMaxSize().testTag(CONTENT)) }
            // The root's imePadding, which reads the inset in layout.
            Box(Modifier.fillMaxWidth().layout { _, constraints -> layout(constraints.maxWidth, ime.roundToPx()) {} })
        }
    }

    private fun ComposeUiTest.composerTop(): Dp = onNodeWithTag(COMPOSER).getUnclippedBoundsInRoot().top

    /**
     * The keyboard's inset over [frames], one value a frame, then held still until it settles.
     */
    private fun ComposeUiTest.animate(frames: List<Int>, each: (Int) -> Unit = {}) {
        for (h in frames) {
            steps.addLast(h.dp)
            tick++
            mainClock.advanceTimeByFrame()
            each(h)
        }
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(SETTLED_MS)
        mainClock.advanceTimeByFrame()
    }

    @Test
    fun `keyboard to panel and back, the composer stays where it is on every frame`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 60, 150, 240, 290, 300))
        settle()
        val top = composerTop()
        val record = mutableListOf<String>()

        // ☺: the keyboard is asked to go, answers a frame or two late, and slides out.
        runOnIdle { panel.open() }
        animate(listOf(300, 300, 280, 230, 160, 90, 30, 0)) { h ->
            record += "to panel, ime ${h}dp: composer top ${composerTop()}"
        }
        settle()
        record += "panel settled: composer top ${composerTop()}"

        // ⌨: the keyboard comes back into the field and rises over the panel.
        runOnIdle { panel.openKeyboard() }
        animate(listOf(0, 0, 40, 120, 210, 270, 300)) { h ->
            record += "to keyboard, ime ${h}dp: composer top ${composerTop()}"
        }
        settle()
        record += "keyboard settled: composer top ${composerTop()}"

        println(record.joinToString("\n"))
        assertEquals(
            listOf(top),
            record.map {
                it.substringAfter("composer top ")
            }.distinct().map { it.removeSuffix(".dp").toFloat().dp },
            record.joinToString("; "),
        )
        assertEquals(Panel.None, panel.shown, "the keyboard replaced the panel")
    }

    @Test
    fun `a keyboard that is slow to start keeps the panel's place until it rises`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 150, 300))
        settle()
        runOnIdle { panel.open() }
        animate(listOf(300, 200, 100, 0))
        settle()
        val top = composerTop()

        runOnIdle { panel.openKeyboard() }
        val record = mutableListOf<String>()
        repeat(SLOW_START_FRAMES) {
            mainClock.advanceTimeByFrame()
            record += "waiting ${it * 16} ms: composer top ${composerTop()}"
        }
        animate(listOf(0, 120, 240, 300)) { h -> record += "rising, ime ${h}dp: composer top ${composerTop()}" }
        settle()
        record += "settled: composer top ${composerTop()}"

        assertEquals(
            listOf(top),
            record.map {
                it.substringAfter("composer top ")
            }.distinct().map { it.removeSuffix(".dp").toFloat().dp },
            record.joinToString("; "),
        )
    }

    @Test
    fun `the panel takes the latest settled keyboard height, not the tallest`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 100, 200, 300))
        settle()
        assertEquals(300.dp, panel.height, "the letters")

        // Gboard's GIF browser, taller than its letters, then the letters again.
        animate(listOf(360, 420, 430))
        settle()
        assertEquals(430.dp, panel.height, "the GIF browser, while it shows")
        animate(listOf(400, 330, 300))
        settle()
        assertEquals(300.dp, panel.height, "the letters again: the panel matches the keyboard it replaces")
    }

    /**
     * ☺ then ⌨ before the keyboard has begun to go: its inset never moves, so nothing
     * restarted the wait for it to settle, the placeholder stayed, and the panel came up under
     * the composer the moment the user put the keyboard away.
     */
    @Test
    fun `a keyboard that never left ends the placeholder, and putting it away shows no panel`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 150, 300))
        settle()

        runOnIdle { panel.open() }
        mainClock.advanceTimeByFrame()
        runOnIdle { panel.openKeyboard() }
        settle()
        assertEquals(Panel.None, panel.shown, "the keyboard is where it was: nothing to hold")

        animate(listOf(200, 100, 0))
        settle()
        assertEquals(Panel.None, panel.shown, "no panel appears as the keyboard goes")
    }

    @Test
    fun `an inset that settles while the window or no message field has focus keeps the keyboard's height`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 100, 200, 300))
        settle()
        assertEquals(300.dp, panel.height, "the chat's letters")

        // The PIN pad: the window and the field lose focus, the chat's keyboard goes, and the
        // pad's shorter one rises and holds while the PIN is typed, then goes when it is
        // accepted.
        runOnIdle {
            window.focused = false
            focusManager.clearFocus()
        }
        animate(listOf(300, 150, 0, 0, 120, 256))
        settle()
        animate(listOf(256, 100, 0))
        runOnIdle { window.focused = true }
        settle()
        assertEquals(300.dp, panel.height, "the PIN pad's keyboard is not the chat's")

        // Back in the app, a keyboard no message field asked for (another field in the
        // window).
        animate(listOf(0, 120, 250))
        settle()
        assertEquals(300.dp, panel.height, "nor is a keyboard for any other field")
    }

    @Test
    fun `each orientation keeps its own keyboard height`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        runOnIdle { window.size = IntSize(PORTRAIT_W, PORTRAIT_H) }
        animate(listOf(0, 150, 300))
        settle()
        assertEquals(300.dp, panel.height, "portrait's letters")

        // Rotated: the keyboard is down, and none has been seen in landscape yet.
        animate(listOf(200, 100, 0))
        runOnIdle { window.size = IntSize(PORTRAIT_H, PORTRAIT_W) }
        settle()
        runOnIdle { panel.open() }
        settle()
        val cap = with(density) { (PORTRAIT_W * 0.45f).toDp() }
        assertTrue(panel.height != 300.dp && panel.height <= cap, "landscape's first panel fits: ${panel.height}, cap $cap")

        runOnIdle { panel.openKeyboard() }
        animate(listOf(0, 100, 200))
        settle()
        runOnIdle { panel.open() }
        animate(listOf(150, 50, 0))
        settle()
        assertEquals(200.dp, panel.height, "landscape's own keyboard")

        runOnIdle { window.size = IntSize(PORTRAIT_W, PORTRAIT_H) }
        settle()
        assertEquals(300.dp, panel.height, "portrait's keyboard again")
    }

    @Test
    fun `a height passed through while the keyboard moves is not kept`() = runComposeUiTest {
        screen()
        mainClock.autoAdvance = false
        animate(listOf(0, 100, 200, 300))
        settle()
        animate(listOf(250, 150, 50, 0))
        settle()
        assertEquals(300.dp, panel.height, "the keyboard's height, not a frame of its exit")
    }

    private companion object {
        const val COMPOSER = "composer"
        const val CONTENT = "panelContent"

        /** Longer than any settling wait. */
        const val SETTLED_MS = 1_000L

        /** A phone's window in pixels, the other way round in landscape. */
        const val PORTRAIT_W = 1_080
        const val PORTRAIT_H = 2_400

        /** About 900 ms of frames, as the device took before the keyboard began to rise. */
        const val SLOW_START_FRAMES = 56
    }
}
