package chat.skein.ui

import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class, ExperimentalComposeRuntimeApi::class)
class SwipeRecompositionTest {

    /** Counts every recompose scope the composition enters. */
    private class Entries : CompositionObserver {
        val entered = AtomicInteger()

        override fun onBeginComposition(composition: ObservableComposition) = Unit

        override fun onScopeEnter(scope: RecomposeScope) {
            entered.incrementAndGet()
        }

        override fun onReadInScope(scope: RecomposeScope, value: Any) = Unit

        override fun onScopeExit(scope: RecomposeScope) = Unit

        override fun onEndComposition(composition: ObservableComposition) = Unit

        override fun onScopeInvalidated(scope: RecomposeScope, value: Any?) = Unit

        override fun onScopeDisposed(scope: RecomposeScope) = Unit
    }

    @Test
    fun `a swipe recomposes nothing, and still replies past the threshold`() = runComposeUiTest {
        val entries = Entries()
        var replied = 0
        val bubble = fixtureBubble(body = "hello there")
        setContent {
            val composition = currentComposer.composition
            remember { composition.setObserver(entries) }
            ChatScreenHarness().Frame {
                BubbleRow(fixtureRow(bubble), actions = BubbleActions(reply = { replied++ }), selection = RowSelection(toggle = {}))
            }
        }
        waitForIdle()

        entries.entered.set(0)
        onNodeWithTag(BubbleTags.BUBBLE).performTouchInput { swipe(center, center + Offset(40.dp.toPx(), 0f), 400) }
        waitForIdle()
        assertEquals(0, entries.entered.get(), "scopes recomposed by a 40dp swipe and its spring back")

        onNodeWithTag(BubbleTags.BUBBLE).performTouchInput { swipe(center, center + Offset(80.dp.toPx(), 0f), 400) }
        waitForIdle()
        assertEquals(1, replied, "a swipe past the threshold still replies")
    }
}
