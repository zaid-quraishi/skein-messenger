package chat.skein.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class FramelessHeadComposeTest {

    private val parent = BubbleQuote(
        messageId = "srv-root",
        senderId = "priya",
        senderName = "Priya",
        body = "Kept this one for the wallpaper",
        type = "text",
        deleted = false,
        attachmentKind = null,
    )

    private val sticker = BubbleSticker("stk-1", 160, 160, emoji = "x")

    private fun ComposeUiTest.quoteJumps(bubble: Bubble) {
        var jumped: String? = null
        setContent { Themed { BubbleRow(fixtureRow(bubble), actions = BubbleActions(jumpToQuote = { jumped = it })) } }
        onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).performClick()
        assertEquals("srv-root", jumped)
    }

    @Test
    fun `a frameless picture sent as a reply shows its quote, and the quote jumps`() = runComposeUiTest {
        val photo = fixturePhoto().copy(mime = "image/png", width = 256, height = 256, borderless = true)
        quoteJumps(fixtureBubble(body = null, mine = true, type = "image", attachment = photo, quote = parent))
    }

    @Test
    fun `a sticker sent as a reply shows its quote, and the quote jumps`() = runComposeUiTest {
        quoteJumps(fixtureBubble(body = null, mine = true, type = "sticker", sticker = sticker, quote = parent))
    }

    @Test
    fun `a received sticker that starts a group run is named`() = runComposeUiTest {
        val bubble = fixtureBubble(body = null, type = "sticker", sticker = sticker, senderName = "Priya")
        setContent { Themed { BubbleRow(fixtureRow(bubble, run = RunPosition.First, group = true)) } }
        assertEquals(1, onAllNodesWithText("Priya", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** A run from Dev Patel that starts with [first], then a text a minute later. */
    private fun ComposeUiTest.runStartingWith(first: List<Bubble>) {
        val then =
            fixtureBubble(
                id = "dev-text",
                body = "that's hilarious",
                senderId = "dev",
                senderName = "Dev Patel",
                createdAt = atLocal(10, 1),
            )
        val rows = transcriptRows((first + then).reversed(), isGroup = true, marker = null, zone = TimeZone.currentSystemDefault())
        setContent { Themed { Column { rows.reversed().forEach { BubbleRow(it) } } } }
        assertEquals(1, onAllNodesWithText("Dev Patel", useUnmergedTree = true).fetchSemanticsNodes().size, "one name for the run")
    }

    @Test
    fun `a run that starts with a jumbo emoji is named once`() = runComposeUiTest {
        runStartingWith(
            listOf(fixtureBubble(id = "dev-1", body = "😂", senderId = "dev", senderName = "Dev Patel", createdAt = atLocal(10, 0))),
        )
    }

    @Test
    fun `a run that starts with a sticker is named once`() = runComposeUiTest {
        runStartingWith(
            listOf(
                fixtureBubble(
                    id = "dev-1",
                    body = null,
                    type = "sticker",
                    sticker = sticker,
                    senderId = "dev",
                    senderName = "Dev Patel",
                    createdAt = atLocal(10, 0),
                ),
            ),
        )
    }

    @Test
    fun `a run that starts with an album is named once`() = runComposeUiTest {
        val album = (1..4).map { n ->
            fixtureBubble(
                id = "dev-$n",
                body = null,
                type = "image",
                attachment = fixturePhoto().copy(serverId = "att-$n"),
                senderId = "dev",
                senderName = "Dev Patel",
                seq = n.toLong(),
                createdAt = atLocal(10, 0) + n * 1_000L,
            )
        }
        runStartingWith(album)
    }
}
