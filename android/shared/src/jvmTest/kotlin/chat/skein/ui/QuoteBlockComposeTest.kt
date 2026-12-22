package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class QuoteBlockComposeTest {

    private val parent = BubbleQuote(
        messageId = "srv-root",
        senderId = "priya",
        senderName = "Priya",
        body = "Kept this one for the wallpaper",
        type = "text",
        deleted = false,
        attachmentKind = null,
    )

    @Test
    fun `in a sent bubble the snippet reads at 4_5 to 1 on the block's fill`() = runComposeUiTest {
        setContent { Row(fixtureBubble(body = "Send me the original please!", mine = true, quote = parent)) }
        val block = onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val image = onRoot().captureToImage()
        val d = density.density
        // The block's far edge, clear of the accent bar and the text.
        val fill = image.pixel((block.right.value * d).toInt() - 3, (((block.top + block.bottom) / 2).value * d).toInt())
        val ratio = wcagContrast(SkeinBubbleColors.Light.onMine, fill)
        assertTrue(ratio >= 4.5, "snippet on block fill ${"%.2f".format(ratio)} (fill $fill)")
    }

    @Test
    fun `a tap on the quote jumps to the parent`() = runComposeUiTest {
        var jumped: String? = null
        setContent {
            Row(fixtureBubble(body = "yes", quote = parent), BubbleActions(jumpToQuote = { jumped = it }))
        }
        onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).performClick()
        assertEquals("srv-root", jumped)
    }

    @Test
    fun `a deleted parent shows the deletion marker`() = runComposeUiTest {
        setContent { Row(fixtureBubble(body = "yes", quote = parent.copy(deleted = true, body = null))) }
        onNodeWithText("This message was deleted", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test
    fun `in the composer the trailing close sits at the block's end`() = runComposeUiTest {
        setContent {
            Themed {
                Box(Modifier.width(360.dp)) {
                    QuoteBlock(
                        parent.copy(body = "Hi"),
                        onClick = null,
                        inBubble = false,
                        modifier = Modifier.fillMaxWidth(),
                        trailing = { Box(Modifier.size(24.dp).testTag("x")) },
                    )
                }
            }
        }
        val block = onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val close = onNodeWithTag("x", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(abs((block.right - close.right).value) <= 1f, "the close ends at ${close.right}, the block at ${block.right}")
    }

    @Test
    fun `in a bubble the quote spans the bubble, which keeps its width`() = runComposeUiTest {
        val body = "A reply a good deal longer than the quote"
        setContent {
            Themed {
                Column(Modifier.width(360.dp).background(SkeinPalette.Linen)) {
                    BubbleRow(fixtureRow(fixtureBubble(id = "quoted", body = body, quote = parent.copy(body = "Hi"))))
                    BubbleRow(fixtureRow(fixtureBubble(id = "plain", body = body)))
                }
            }
        }
        val bubbles = onAllNodes(hasTestTag(BubbleTags.BUBBLE), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
        val quoted =
            with(density) {
                bubbles[0].let { androidx.compose.ui.unit.DpRect(it.left.toDp(), it.top.toDp(), it.right.toDp(), it.bottom.toDp()) }
            }
        val plain =
            with(density) {
                bubbles[1].let { androidx.compose.ui.unit.DpRect(it.left.toDp(), it.top.toDp(), it.right.toDp(), it.bottom.toDp()) }
            }
        val block = onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(
            abs((quoted.right - 10.dp - block.right).value) <= 1f,
            "the quote ends at ${block.right}, the bubble's inside at ${quoted.right - 10.dp}",
        )
        assertTrue(
            abs(((quoted.right - quoted.left) - (plain.right - plain.left)).value) <= 1f,
            "the bubble is ${quoted.right - quoted.left} wide, the same body alone ${plain.right - plain.left}",
        )
    }

    @Test
    fun `a quoted photo's thumbnail sits at the end of the block`() = runComposeUiTest {
        val red = androidx.compose.ui.graphics.ImageBitmap(160, 160).also { bitmap ->
            androidx.compose.ui.graphics.Canvas(bitmap).drawRect(
                androidx.compose.ui.geometry.Rect(0f, 0f, 160f, 160f),
                androidx.compose.ui.graphics.Paint().apply { color = androidx.compose.ui.graphics.Color.Red },
            )
        }
        val photo = parent.copy(body = null, type = "media", attachmentKind = "image", thumbPath = "t")
        val body = "That looks amazing, where was this taken? I have to go there next summer"
        setContent {
            Themed {
                Column(Modifier.width(360.dp).background(SkeinPalette.Linen)) {
                    BubbleRow(
                        fixtureRow(fixtureBubble(id = "theirs", body = body, quote = photo)),
                        media = BubbleMedia(decode = { _, _ ->
                            red
                        }),
                    )
                    BubbleRow(
                        fixtureRow(fixtureBubble(id = "mine", body = body, mine = true, quote = photo)),
                        media = BubbleMedia(decode = {
                                _,
                                _,
                            ->
                            red
                        }),
                    )
                }
            }
        }
        waitForIdle()
        val image = onRoot().captureToImage()
        val d = density.density
        onAllNodes(hasTestTag(BubbleTags.QUOTE), useUnmergedTree = true).fetchSemanticsNodes().forEachIndexed { i, node ->
            val block = node.boundsInRoot
            val y = ((block.top + block.bottom) / 2).toInt()
            val reddest = (block.left.toInt() until block.right.toInt()).lastOrNull { x ->
                val c = image.pixel(x, y)
                c.red > 0.8f && c.green < 0.2f && c.blue < 0.2f
            }
            val right = requireNotNull(reddest) { "block $i shows its thumbnail" }
            assertTrue(
                block.right - right <= (8f + 1f) * d,
                "block $i: the thumbnail ends ${(block.right - right) / d}dp before the block's end",
            )
        }
    }

    @Test
    fun `a long quoted parent is isolated once per quote, not once per emission`() = runComposeUiTest {
        val long = (1..80).joinToString(" ") { "see https://example.com/page$it or mail a$it@example.com now" }.take(4_096)
        val quoted = parent.copy(body = long)
        var emission by mutableStateOf(0)
        val start = isolateCalls
        setContent {
            val e = emission
            Themed {
                Column(Modifier.width(360.dp)) {
                    repeat(8) { i ->
                        BubbleRow(
                            fixtureRow(fixtureBubble(id = "r$i", body = "reply $i", quote = quoted)),
                            actions = BubbleActions(jumpToQuote = { e.hashCode() }),
                        )
                    }
                }
            }
        }
        waitForIdle()
        repeat(20) {
            emission++
            waitForIdle()
        }
        assertEquals(8, isolateCalls - start, "one link pass per quote")
    }

    @androidx.compose.runtime.Composable
    private fun Row(bubble: Bubble, actions: BubbleActions = BubbleActions()) = Themed {
        Box(Modifier.width(360.dp).background(SkeinPalette.Linen)) { BubbleRow(fixtureRow(bubble), actions = actions) }
    }
}
