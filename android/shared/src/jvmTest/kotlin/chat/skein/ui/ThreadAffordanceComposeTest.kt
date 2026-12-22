package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ThreadAffordanceComposeTest {

    @Test
    fun `a parent with two replies shows no reply count`() = runComposeUiTest {
        val parent = fixtureBubble(body = "Who's in for kayaking?").copy(replyCount = 2)
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(parent)) } } }

        assertEquals(0, onAllNodes(hasText("repl", substring = true)).fetchSemanticsNodes().size)
    }

    @Test
    fun `a tombstoned parent with a reply shows no reply count`() = runComposeUiTest {
        val parent = fixtureBubble(body = null, deleted = true).copy(replyCount = 1)
        setContent { Themed { Box(Modifier.width(360.dp)) { BubbleRow(fixtureRow(parent)) } } }

        assertEquals(0, onAllNodes(hasText("repl", substring = true)).fetchSemanticsNodes().size)
    }
}
