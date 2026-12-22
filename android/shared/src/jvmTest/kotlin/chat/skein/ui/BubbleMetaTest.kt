package chat.skein.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.v2.runComposeUiTest
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class BubbleMetaTest {

    private val colors = SkeinBubbleColors.Light
    private val error = Color(0xFFA33B2A)

    @Test
    fun `every sendState and tick pair maps to exactly one of the five states`() {
        val expected = mapOf(
            SendState.Failed to MetaTick.Failed,
            SendState.Queued to MetaTick.Queued,
        )
        for (state in SendState.entries) {
            for (tick in Tick.entries) {
                val got = metaTickFor(state, tick)
                val want = expected[state] ?: when (tick) {
                    Tick.Read -> MetaTick.Read
                    Tick.Delivered -> MetaTick.Delivered
                    Tick.Sent, Tick.None -> MetaTick.Sent
                }
                assertEquals(want, got, "$state/$tick")
            }
        }
        assertEquals(5, MetaTick.entries.size)
    }

    @Test
    fun `each state has D5's icon and colour`() {
        assertEquals(
            TickVisual(Icons.Outlined.Schedule, colors.mineMeta),
            tickVisual(MetaTick.Queued, colors, onFill = true, error = error),
        )
        assertEquals(TickVisual(Icons.Filled.Done, colors.mineMeta), tickVisual(MetaTick.Sent, colors, onFill = true, error = error))
        assertEquals(
            TickVisual(Icons.Filled.DoneAll, colors.mineMeta),
            tickVisual(MetaTick.Delivered, colors, onFill = true, error = error),
        )
        assertEquals(TickVisual(Icons.Filled.DoneAll, colors.tickRead), tickVisual(MetaTick.Read, colors, onFill = true, error = error))
        // On my own fill a failure is the pale red that reads there; off it, the error red.
        assertEquals(TickVisual(Icons.Filled.Error, colors.failedOnMine), tickVisual(MetaTick.Failed, colors, onFill = true, error = error))
        assertEquals(TickVisual(Icons.Filled.Error, error), tickVisual(MetaTick.Failed, colors, onFill = false, error = error))
    }

    @Test
    fun `a tint changes the colour and never the icon`() {
        val tint = Color(0xFF123456)
        MetaTick.entries.forEach { state ->
            val plain = tickVisual(state, colors, onFill = true, error = error)
            val tinted = tickVisual(state, colors, onFill = true, error = error, tint = tint)
            assertEquals(plain.icon, tinted.icon, "$state keeps its icon")
            assertEquals(tint, tinted.color, "$state takes the tint")
        }
    }

    @Test
    fun `the meta reads as one sentence, and the old glyphs are gone`() = runComposeUiTest {
        val bubble = fixtureBubble(mine = true, tick = Tick.Read, createdAt = atLocal(19, 37))
        setContent { Themed { BubbleMeta(bubble) } }
        onNodeWithContentDescription("Sent 19:37, read").assertExists()
        assertEquals(0, onAllNodesWithText("✓", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText("◷", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `a queued message of mine shows the clock icon, never the glyph`() = runComposeUiTest {
        val bubble = fixtureBubble(mine = true, seq = null, sendState = SendState.Queued, tick = Tick.None, createdAt = atLocal(10, 5))
        setContent { Themed { BubbleMeta(bubble) } }
        onNodeWithContentDescription("Waiting to send, 10:05").assertExists()
        assertEquals(0, onAllNodesWithText("◷", substring = true, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `a failed message of mine reads Not sent, never Sent`() = runComposeUiTest {
        val bubble = fixtureBubble(mine = true, seq = null, sendState = SendState.Failed, tick = Tick.None, createdAt = atLocal(19, 37))
        setContent { Themed { BubbleMeta(bubble) } }
        onNodeWithContentDescription("Not sent, 19:37").assertExists()
        assertEquals(0, onAllNodesWithContentDescription("Sent 19:37", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `my own deleted message reads Sent, never Received`() = runComposeUiTest {
        val bubble = fixtureBubble(mine = true, body = null, deleted = true, createdAt = atLocal(11, 30))
        setContent { Themed { BubbleMeta(bubble) } }
        onNodeWithContentDescription("Sent 11:30").assertExists()
        assertEquals(0, onAllNodesWithContentDescription("Received", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `a message from someone in a group names them in the meta`() = runComposeUiTest {
        val bubble = fixtureBubble(senderName = "Kabir Singh", createdAt = atLocal(0, 14))
        val gone = fixtureBubble(id = "local-2", senderName = null, createdAt = atLocal(0, 15)).copy(senderDeleted = true)
        setContent {
            Themed {
                androidx.compose.foundation.layout.Column {
                    BubbleMeta(bubble)
                    BubbleMeta(gone)
                }
            }
        }
        onNodeWithContentDescription("Received 00:14 from Kabir Singh").assertExists()
        onNodeWithContentDescription("Received 00:15 from Deleted account").assertExists()
    }

    @Test
    fun `in Hindi the three states read as they are`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("hi"))
        try {
            runComposeUiTest {
                val queued =
                    fixtureBubble(
                        id = "q",
                        mine = true,
                        seq = null,
                        sendState = SendState.Queued,
                        tick = Tick.None,
                        createdAt = atLocal(10, 5),
                    )
                val failed =
                    fixtureBubble(
                        id = "f",
                        mine = true,
                        seq = null,
                        sendState = SendState.Failed,
                        tick = Tick.None,
                        createdAt = atLocal(19, 37),
                    )
                val gone = fixtureBubble(id = "d", mine = true, body = null, deleted = true, createdAt = atLocal(11, 30))
                setContent {
                    Themed {
                        androidx.compose.foundation.layout.Column {
                            BubbleMeta(queued)
                            BubbleMeta(failed)
                            BubbleMeta(gone)
                        }
                    }
                }
                onNodeWithContentDescription("भेजा जाना बाकी, 10:05").assertExists()
                onNodeWithContentDescription("नहीं भेजा गया, 19:37").assertExists()
                onNodeWithContentDescription("11:30 पर भेजा गया").assertExists()
                assertEquals(0, onAllNodesWithContentDescription("पर भेजा गया, नहीं भेजा गया", substring = true).fetchSemanticsNodes().size)
                assertEquals(0, onAllNodesWithContentDescription("पर मिला", substring = true).fetchSemanticsNodes().size)
            }
        } finally {
            Locale.setDefault(before)
        }
    }
}
