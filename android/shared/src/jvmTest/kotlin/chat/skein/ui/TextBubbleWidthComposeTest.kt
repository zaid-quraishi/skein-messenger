package chat.skein.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class TextBubbleWidthComposeTest {

    private val parent = BubbleQuote(
        messageId = "srv-root",
        senderId = "priya",
        senderName = "Priya",
        body = "Hi",
        type = "text",
        deleted = false,
        attachmentKind = null,
    )

    private fun ComposeUiTest.render(bodies: List<String>, quote: BubbleQuote? = null) = setContent {
        Themed {
            Column(Modifier.width(360.dp)) {
                bodies.forEachIndexed { i, body ->
                    BubbleRow(fixtureRow(fixtureBubble(id = "m$i", body = body, mine = true, quote = quote)))
                }
            }
        }
    }

    private fun ComposeUiTest.all(tag: String): List<DpRect> =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().map { node ->
            with(density) { node.boundsInRoot.let { DpRect(it.left.toDp(), it.top.toDp(), it.right.toDp(), it.bottom.toDp()) } }
        }

    @Test
    fun `the time sits at the bottom-end of every text bubble, which hugs its longest line`() = runComposeUiTest {
        render(listOf("Good morning everyone", "Good morning everyone\nok", "Shopping for tonight:\nmilk\neggs"))
        val bubbles = all(BubbleTags.BUBBLE)
        val metas = all(BubbleTags.META)
        bubbles.zip(metas).forEachIndexed { i, (bubble, meta) ->
            assertEquals(10f, (bubble.right - meta.right).value, 1f, "bubble $i: the time is 10dp from the edge")
        }
        val oneLine = bubbles[0].right - bubbles[0].left
        val twoLines = bubbles[1].right - bubbles[1].left
        val meta = metas[0].right - metas[0].left
        assertEquals((oneLine - 6.dp - meta).value, twoLines.value, 1f, "the '\\nok' bubble is as wide as its longest line")
    }

    @Test
    fun `a quoted two-line reply keeps its time at the end and its quote spanning`() = runComposeUiTest {
        render(listOf("Good morning everyone\nok"), quote = parent)
        val bubble = all(BubbleTags.BUBBLE).single()
        val meta = all(BubbleTags.META).single()
        val block = all(BubbleTags.QUOTE).single()
        assertEquals(10f, (bubble.right - meta.right).value, 1f, "the time at the end")
        assertEquals(10f, (bubble.right - block.right).value, 1f, "the quote spans the bubble")
    }
}
