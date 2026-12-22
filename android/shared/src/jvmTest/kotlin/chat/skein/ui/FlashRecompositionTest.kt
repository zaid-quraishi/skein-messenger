package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FlashRecompositionTest {

    @Test
    fun `a jump's flash recomposes no row but its target`() = runComposeUiTest {
        val rows = fixtureRows(total = 40, unread = 0)
        val compositions = mutableMapOf<String, Int>()
        var jump by mutableStateOf<JumpRequest?>(null)
        setContent {
            Themed {
                Box(Modifier.size(360.dp, 640.dp)) {
                    Transcript(
                        rows = rows,
                        listState = rememberLazyListState(),
                        ready = true,
                        jumpTarget = null,
                        jump = jump,
                        onJumpHandled = { jump = null },
                        newestKey = rows.first().key,
                        scrolledToBottom = emptyFlow(),
                        paging = TranscriptPaging(onLoadOlder = {}),
                        modifier = Modifier.fillMaxWidth(),
                    ) { row, _, flash -> ProbeRow(row, flash) { compositions[row.key] = (compositions[row.key] ?: 0) + 1 } }
                }
            }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        jump = JumpRequest(TARGET, 1)
        // The scroll lands within a few frames; then count only what the fade costs.
        mainClock.advanceTimeBy(SETTLE_MS)
        compositions.clear()
        repeat((FLASH_MS / FRAME_MS).toInt()) { mainClock.advanceTimeBy(FRAME_MS) }
        mainClock.autoAdvance = true
        waitForIdle()
        val others = compositions.filterKeys { it != "m$TARGET" }.values.sum()
        assertTrue(others == 0, "rows other than the target recomposed $others times during the flash")
        assertTrue(compositions.values.sum() < BUDGET, "the flash cost ${compositions.values.sum()} row compositions")
    }

    /** The control: the flash still draws, read from its strength while drawing. */
    @Test
    fun `the flash tints the bubble while its strength is up`() = runComposeUiTest {
        var strength by mutableFloatStateOf(1f)
        setContent { Themed { BubbleRow(fixtureRow(fixtureBubble(body = "flash me")), highlight = { strength }) } }
        val bubble = onNode(hasTestTag(BubbleTags.BUBBLE) and hasText("flash me"))
        val lit = bubble.captureToImage().toPixelMap()
        val bounds = bubble.fetchSemanticsNode().size
        val at = lit[bounds.width / 2, 4]
        strength = 0f
        waitForIdle()
        bubble.captureToImage().toPixelMap().let { unlit -> assertNotEquals(at, unlit[bounds.width / 2, 4], "the tint was drawn") }
    }

    private companion object {
        const val TARGET = 30L
        const val FLASH_MS = 1_600L
        const val FRAME_MS = 16L
        const val SETTLE_MS = 64L
        const val BUDGET = 10
    }
}

@Composable
private fun ProbeRow(row: TranscriptRow, flash: (() -> Float)?, onCompose: () -> Unit) {
    SideEffect { onCompose() }
    Box(Modifier.fillMaxWidth().height(ROW_DP.dp)) { Text("${row.bubble.body} ${if (flash != null) "flashing" else ""}") }
}
