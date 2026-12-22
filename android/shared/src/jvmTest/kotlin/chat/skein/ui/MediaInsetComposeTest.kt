package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MediaInsetComposeTest {

    @Test
    fun `the picture sits 3dp inside its bubble`() = runComposeUiTest {
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(photo(caption = null))) } } }
        val bubble = bounds(BubbleTags.BUBBLE)
        val media = bounds(BubbleTags.MEDIA)
        assertEquals(3f, (media.left - bubble.left).value, 0.5f, "left inset")
        assertEquals(3f, (bubble.right - media.right).value, 0.5f, "right inset")
        assertEquals(3f, (media.top - bubble.top).value, 0.5f, "top inset")
        assertEquals(3f, (bubble.bottom - media.bottom).value, 0.5f, "bottom inset, with no caption")
    }

    @Test
    fun `a captionless photo shows its time on the picture`() = runComposeUiTest {
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(photo(caption = null))) } } }
        val media = bounds(BubbleTags.MEDIA)
        val meta = bounds(BubbleTags.META)
        assertTrue(
            meta.left >= media.left && meta.right <= media.right && meta.top >= media.top && meta.bottom <= media.bottom,
            "$meta inside $media",
        )
    }

    @Test
    fun `a captioned photo shows its time after the caption`() = runComposeUiTest {
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(photo(caption = "The view from Nani's balcony"))) } } }
        val media = bounds(BubbleTags.MEDIA)
        val meta = bounds(BubbleTags.META)
        assertTrue(meta.top >= media.bottom, "the time is below the picture, beside the caption's last line")
    }

    @Test
    fun `a captioned photo puts its time at the bubble's bottom-end`() = runComposeUiTest {
        val long = "The roof at dusk, from the hill behind the temple, where the whole old town lights up at once"
        setContent {
            Themed {
                // Two columns side by side, so all four bubbles fit the test window's height.
                androidx.compose.foundation.layout.Row {
                    androidx.compose.foundation.layout.Column(Modifier.width(360.dp)) {
                        BubbleRow(fixtureRow(photo(caption = "Nice", mine = true, id = "a")))
                        BubbleRow(fixtureRow(photo(caption = "Nice", mine = false, id = "b")))
                    }
                    androidx.compose.foundation.layout.Column(Modifier.width(360.dp)) {
                        BubbleRow(fixtureRow(photo(caption = "The roof at dusk, from the hill\nok", mine = true, id = "c")))
                        BubbleRow(fixtureRow(photo(caption = long, mine = true, id = "d")))
                    }
                }
            }
        }
        val bubbles = all(BubbleTags.BUBBLE)
        val metas = all(BubbleTags.META)
        val medias = all(BubbleTags.MEDIA)
        bubbles.indices.forEach { i ->
            assertEquals(8f, (bubbles[i].right - metas[i].right).value, 1f, "bubble $i: 8dp from the right")
            assertEquals((bubbles[i].bottom - 6.dp).value, metas[i].bottom.value, 1f, "bubble $i: at the bottom")
            assertTrue(metas[i].top >= medias[i].bottom, "bubble $i: under the picture")
        }
    }

    private fun photo(caption: String?, mine: Boolean = false, id: String = "local-1") =
        fixtureBubble(id = id, body = caption, mine = mine, type = "media", attachment = fixturePhoto())

    private fun androidx.compose.ui.test.ComposeUiTest.all(tag: String): List<DpRect> =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            with(density) { node.boundsInRoot.let { DpRect(it.left.toDp(), it.top.toDp(), it.right.toDp(), it.bottom.toDp()) } }
        }

    private fun androidx.compose.ui.test.ComposeUiTest.bounds(tag: String): DpRect =
        onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
}
