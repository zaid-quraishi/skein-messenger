package chat.skein.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class GroupRunSemanticsTest {

    @Test
    fun `every bubble of a group run names its sender once, and the avatar is silent`() = runComposeUiTest {
        val runs = listOf(RunPosition.First, RunPosition.Middle, RunPosition.Last)
        val bubbles = listOf("Good idea", "Classic", "Third one").mapIndexed { i, body ->
            fixtureBubble(id = "k$i", body = body, senderId = "kabir", senderName = "Kabir Singh", createdAt = atLocal(0, 14 + i))
        }
        setContent {
            Themed {
                Column {
                    bubbles.zip(runs).forEach { (bubble, run) ->
                        BubbleRow(fixtureRow(bubble, run = run, group = true), selection = RowSelection(toggle = {}))
                    }
                }
            }
        }

        val nodes = onAllNodesWithTag(BubbleTags.BUBBLE).fetchSemanticsNodes()
        assertEquals(3, nodes.size)
        nodes.forEach { node ->
            val said = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            assertEquals(1, said.sumOf { Regex("Kabir Singh").findAll(it).count() }, "one name in $said")
        }
        assertEquals(0, onAllNodesWithText("KS").fetchSemanticsNodes().size, "the avatar reads nothing")
    }
}
