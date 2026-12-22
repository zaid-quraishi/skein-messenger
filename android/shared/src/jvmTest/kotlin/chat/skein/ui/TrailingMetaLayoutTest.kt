package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TrailingMetaLayoutTest {

    @Test
    fun `a short line takes the meta on the same line, and the bubble is one line tall`() = runComposeUiTest {
        setContent { Frame("Yay 🎉", 200) }
        val frame = bounds("frame")
        val text = bounds("text")
        val meta = bounds("meta")
        assertEquals(text.height.value, frame.height.value, 0.5f, "the bubble is exactly the text's height")
        assertTrue(meta.left >= text.right, "the meta sits after the text on its line")
        assertTrue(meta.bottom <= frame.bottom + 0.5.dp && meta.top >= frame.top, "on the same line")
    }

    @Test
    fun `a last line that fills the width drops the meta to its own line`() = runComposeUiTest {
        // "Hello" at 16sp and "19:37" at 12sp plus the 6dp gap do not fit 60dp side by side.
        setContent { Frame("Hello", 60) }
        val frame = bounds("frame")
        val text = bounds("text")
        val meta = bounds("meta")
        assertTrue(meta.top >= text.bottom - 0.5.dp, "the meta is below the text")
        assertEquals((text.height + meta.height).value, frame.height.value, 0.5f)
    }

    @Test
    fun `a right-to-left last line always drops the meta`() = runComposeUiTest {
        setContent { Frame("שלום", 200) }
        val text = bounds("text")
        val meta = bounds("meta")
        assertTrue(meta.top >= text.bottom - 0.5.dp, "RTL: the meta drops below, where it cannot collide")
    }

    @Test
    fun `the meta never overlaps the text`() = runComposeUiTest {
        var body by mutableStateOf("ok")
        setContent { Frame(body, 200) }
        for (candidate in listOf("ok", "Hello there", "Hello there, how are you doing", "A line long enough to wrap onto two lines here")) {
            body = candidate
            waitForIdle()
            val text = bounds("text")
            val meta = bounds("meta")
            val layout = textLayout()
            val last = layout.lineCount - 1
            val lastTop = text.top + (layout.getLineTop(last) / density.density).dp
            val lastRight = text.left + (layout.getLineRight(last) / density.density).dp
            val sharesLastLine = meta.top < text.bottom - 0.5.dp && meta.bottom > lastTop + 0.5.dp
            assertTrue(!sharesLastLine || meta.left >= lastRight, "\"$candidate\": the meta overlaps the last line")
            assertTrue(meta.top >= lastTop - 0.5.dp, "\"$candidate\": the meta rides above the last line")
        }
    }

    /**
     * An edit can keep a body's size and change only its last line's length. The text then
     * re-measures on its own, and the time stayed where the old last line had left room: over
     * the new one. Two bodies of one size by construction, whatever font the machine has.
     */
    @Test
    fun `an edit that keeps the size but fills the last line moves the meta off it`() = runComposeUiTest {
        val line = "WWWWWWWWWW"
        var body by mutableStateOf("$line\ni")
        var width by mutableStateOf(400)
        setContent { Frame(body, width) }
        val textBefore = bounds("text")
        width = (textBefore.right - textBefore.left).value.toInt() + 2
        waitForIdle()
        assertTrue(bounds("meta").top < bounds("text").bottom - 0.5.dp, "the meta shares the short last line")
        body = "$line\n$line"
        waitForIdle()
        assertEquals(textBefore, bounds("text"), "the edit did not change the text's size")
        assertTrue(bounds("meta").top >= bounds("text").bottom - 0.5.dp, "the meta drops below the full last line")
    }

    @Composable
    private fun Frame(body: String, width: Int) {
        Box(Modifier.width(width.dp)) {
            TrailingMetaLayout(
                text = { onLayout -> Text(body, fontSize = 16.sp, onTextLayout = onLayout, modifier = Modifier.testTag("text")) },
                meta = { Text("19:37", fontSize = 12.sp, modifier = Modifier.testTag("meta")) },
                modifier = Modifier.testTag("frame"),
            )
        }
    }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun ComposeUiTest.textLayout(): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        onNodeWithTag("text").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(out)
        return out.single()
    }
}
