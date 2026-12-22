package chat.skein.ui

import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.sync.TypingSignal
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalComposeRuntimeApi::class)
class ProgressRecompositionTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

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
    fun `an upload in another chat recomposes nothing here`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hello"), wire(2, body = "there"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        val entries = Entries()
        setContent {
            val composition = currentComposer.composition
            remember { composition.setObserver(entries) }
            harness.Screen(vm)
        }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.size == 2 }
        waitForIdle()

        entries.entered.set(0)
        for (n in 1..CHUNKS) {
            c.mediaProgress.publish("other-chat-client", n * CHUNK, CHUNKS * CHUNK)
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }

        assertEquals(0, entries.entered.get(), "scopes recomposed by $CHUNKS progress chunks for another chat")
    }

    @Test
    fun `a peer starting to type costs the same with 2 rows as with 12`() {
        val two =
            scopes(2, mine = false) { c -> c.typing.emit(TypingSignal(HARNESS_CID, "peer", on = true, at = c.platform.clock.nowMillis())) }
        val twelve =
            scopes(12, mine = false) { c -> c.typing.emit(TypingSignal(HARNESS_CID, "peer", on = true, at = c.platform.clock.nowMillis())) }
        println("typing scopes: 2 rows = $two, 12 rows = $twelve")
        assertTrue(twelve - two <= ROW_SLACK, "12 rows cost $twelve scopes, 2 rows $two: the unchanged rows recomposed")
    }

    @Test
    fun `a receipt for one row costs the same with 2 rows as with 12`() {
        val read: (AppContainer, Int) -> Unit = { c, rows ->
            c.db.participantQueries.setRead(seq = rows - 1L, at = 1L, cid = HARNESS_CID, userId = "peer")
        }
        val two = scopes(2, mine = true) { c -> read(c, 2) }
        val twelve = scopes(12, mine = true) { c -> read(c, 12) }
        println("receipt scopes: 2 rows = $two, 12 rows = $twelve")
        // The row list changed, so the lazy list revisits every visible item; each unchanged
        // one may cost its item's bookkeeping and the calls that skip, never its bubble (about
        // 32).
        assertTrue(twelve - two <= 10 * ITEM_SLACK, "12 rows cost $twelve scopes, 2 rows $two: the unchanged bubbles recomposed")
    }

    /**
     * The scopes one emission recomposes with [rows] messages on screen, all from the peer or,
     * when [mine], all mine with the peer's read watermark two below the newest.
     */
    private fun scopes(rows: Int, mine: Boolean, act: (AppContainer) -> Unit): Int {
        var entered = -1
        runComposeUiTest {
            val sender = if (mine) HARNESS_ME else "peer"
            val c = runBlocking { harness.container((1..rows.toLong()).map { wire(it, body = "line $it", sender = sender) }) }
            c.db.participantQueries.upsertParticipant(HARNESS_CID, "peer", "member", 0L, rows - 2L, null, rows.toLong(), null)
            val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
            val entries = Entries()
            setContent {
                val composition = currentComposer.composition
                remember { composition.setObserver(entries) }
                harness.Screen(vm)
            }
            waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.size == rows }
            waitForIdle()
            val before = vm.state.value
            entries.entered.set(0)
            act(c)
            waitUntil("the emission lands", 5_000) { vm.state.value != before }
            mainClock.advanceTimeByFrame()
            waitForIdle()
            entered = entries.entered.get()
        }
        screens.closeAll()
        return entered
    }

    /**
     * The positive control: the uploading bubble itself still draws its progress as it moves.
     */
    @Test
    fun `the uploading bubble draws its own progress`() = runComposeUiTest {
        var fraction by mutableStateOf<Float?>(0.25f)
        val queued =
            fixtureBubble(body = null, mine = true, type = "image", seq = null, sendState = SendState.Queued, attachment = fixturePhoto())
        setContent { Themed { BubbleRow(fixtureRow(queued), media = BubbleMedia(transfer = { fraction })) } }
        fun shown() = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.ProgressBarRangeInfo].current }
        waitForIdle()
        assertEquals(listOf(0.25f), shown())

        fraction = 0.75f
        waitForIdle()
        assertEquals(listOf(0.75f), shown())
        fraction = null
        waitForIdle()
        assertEquals(emptyList(), shown())
    }

    private companion object {
        const val CHUNKS = 10
        const val CHUNK = 1_000L

        /**
         * Ten more unchanged rows may cost this much at most: their row scopes, not their
         * bubbles.
         */
        const val ROW_SLACK = 30

        /**
         * What one unchanged row may cost when the row list changes around it: the lazy item's
         * own scopes and the skipped item, row and bubble calls, where the bubble recomposed
         * cost about 33.
         */
        const val ITEM_SLACK = 15
    }
}
