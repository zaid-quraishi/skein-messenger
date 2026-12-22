package chat.skein.ui

import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SyncThreadIdleTest {

    /**
     * Over 60 frames of [state], how many frames wrote state and how many left work pending.
     */
    private fun ComposeUiTest.busyFrames(state: ThreadState): Pair<Int, Int> {
        mainClock.autoAdvance = false
        setContent { Themed { SyncThread(state) } }
        repeat(5) { mainClock.advanceTimeByFrame() }
        var writes = 0
        var pending = 0
        var wrote = false
        val handle = Snapshot.registerApplyObserver { changed, _ -> if (changed.isNotEmpty()) wrote = true }
        try {
            repeat(FRAMES) {
                wrote = false
                mainClock.advanceTimeByFrame()
                Snapshot.sendApplyNotifications()
                if (wrote) writes++
                if (Recomposer.runningRecomposers.value.any { it.hasPendingWork }) pending++
            }
        } finally {
            handle.dispose()
        }
        return writes to pending
    }

    @Test
    fun `a live thread asks for no frames`() = runComposeUiTest {
        assertEquals(0 to 0, busyFrames(ThreadState.Live), "frames that wrote state, frames left pending")
    }

    @Test
    fun `a frayed thread asks for no frames`() = runComposeUiTest {
        assertEquals(0 to 0, busyFrames(ThreadState.Frayed), "frames that wrote state, frames left pending")
    }

    /**
     * The control: the weave still animates, so the two above cannot pass by measuring
     * nothing.
     */
    @Test
    fun `a weaving thread moves every frame`() = runComposeUiTest {
        val (writes, pending) = busyFrames(ThreadState.Weaving)
        assertTrue(writes >= FRAMES - 1, "the weave wrote on $writes of $FRAMES frames")
        assertTrue(pending >= FRAMES - 1, "the weave asked for $pending of $FRAMES frames")
    }

    private companion object {
        const val FRAMES = 60
    }
}
