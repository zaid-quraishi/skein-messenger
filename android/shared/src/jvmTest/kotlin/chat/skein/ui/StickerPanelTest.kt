package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import chat.skein.net.WireSticker
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class StickerPanelTest {

    private val harness = ChatScreenHarness()

    @AfterTest
    fun close() = harness.booted.forEach { it.appScope.cancel() }

    private val attribution = "Noto Emoji Animation © Google, CC BY 4.0, https://googlefonts.github.io/noto-emoji-animation/. " +
        "Modified: converted to animated WebP at 512 px and cut to the frames Skein plays."

    @Test
    fun `the credit line is the grid's last item, in full, and opens Acknowledgements`() = runComposeUiTest {
        var opened = 0
        val stickers = (1..24).map { StickerCellItem("s$it", "😀") }
        setContent {
            Themed {
                Box(Modifier.width(360.dp).height(300.dp)) {
                    StickerGrid(stickers, attribution, onPick = {}, onOpenAcknowledgements = { opened++ })
                }
            }
        }
        onNodeWithTag(PanelTags.GRID).performScrollToNode(hasTestTag(PanelTags.CREDIT))
        val credit = onNode(hasTestTag(PanelTags.CREDIT) and hasAnyAncestor(hasTestTag(PanelTags.GRID)), useUnmergedTree = true)
        val node = credit.fetchSemanticsNode()
        assertEquals(attribution, node.config[SemanticsProperties.Text].joinToString(""))
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertFalse(layouts.first().hasVisualOverflow, "the whole line shows")

        credit.performClick()
        assertEquals(1, opened)
    }

    /**
     * Found on the emulator: a pack's stickers load a frame after the tab, and the credit,
     * alone on that first frame, was the item the grid kept in view, so the tab opened at the
     * pack's end.
     */
    @Test
    fun `a pack whose stickers arrive after the first frame opens at its first sticker`() = runComposeUiTest {
        var stickers by mutableStateOf(emptyList<StickerCellItem>())
        setContent {
            Themed {
                Box(Modifier.width(360.dp).height(300.dp)) {
                    StickerGrid(stickers, attribution, onPick = {}, onOpenAcknowledgements = {})
                }
            }
        }
        waitForIdle()
        stickers = (1..40).map { StickerCellItem("s$it", "e$it") }
        waitForIdle()
        onNodeWithContentDescription("Sticker: e1").assertIsDisplayed()
        onNodeWithTag(PanelTags.CREDIT, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `Recent is my three distinct sent stickers, newest first`() = runTest {
        val c = harness.container(
            listOf(
                sticker(1, "a", HARNESS_ME),
                sticker(2, "b", HARNESS_ME),
                sticker(3, "a", HARNESS_ME),
                sticker(4, "z", "peer"),
                sticker(5, "c", HARNESS_ME),
            ),
        )
        assertEquals(listOf("c", "a", "b"), c.panelRecents.stickers().first().map { it.sticker_id })
    }

    private fun sticker(seq: Long, id: String, sender: String) = wire(seq, body = null, sender = sender, type = "sticker")
        .copy(sticker = WireSticker(id = id, width = 512, height = 512, emoji = "😀"))
}
