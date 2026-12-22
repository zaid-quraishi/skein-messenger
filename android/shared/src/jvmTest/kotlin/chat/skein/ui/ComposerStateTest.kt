package chat.skein.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import chat.skein.format.Markdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComposerStateTest {

    @Test
    fun `a mention chip replaces the trailing token and appends a space`() {
        assertEquals("hi @asha ", mentionCompletion("hi @as", "asha"))
    }

    @Test
    fun `text before the AT sign survives untouched`() {
        assertEquals("tell @bob and @asha ", mentionCompletion("tell @bob and @as", "asha"))
    }

    @Test
    fun `a bare AT with nothing typed yet still completes`() {
        assertEquals("@asha ", mentionCompletion("@", "asha"))
    }

    @Test
    fun `the completion lands the caret at its own end`() {
        val state = TextFieldState("hi @as", TextRange(6))
        state.setTextAndPlaceCursorAtEnd(mentionCompletion(state.text.toString(), "asha"))
        assertEquals("hi @asha ", state.text.toString())
        assertEquals(TextRange(state.text.length), state.selection, "the cursor sits after the trailing space, not mid-word")
    }

    /** [FormatBar]'s own recipe, exactly as it writes into [TextFieldState.edit]. */
    private fun applyFormat(state: TextFieldState, marker: Char) {
        val range = state.selection
        val wrapped = Markdown.toggleMarker(state.text.toString(), range.min, range.max, marker)
        state.edit {
            replace(0, length, wrapped.text)
            selection = TextRange(wrapped.start, wrapped.end)
        }
    }

    @Test
    fun `bolding a selection wraps it and keeps the same characters selected`() {
        val state = TextFieldState("say loud now", TextRange(4, 8))
        applyFormat(state, '*')
        assertEquals("say *loud* now", state.text.toString())
        // The wrapped word, not the markers, stays selected — a second press must see it
        // wrapped and undo it.
        assertEquals("loud", state.text.toString().substring(state.selection.min, state.selection.max))
    }

    @Test
    fun `bolding an already-bold selection unwraps it, on the field exactly as on the string`() {
        val state = TextFieldState("say *loud* now", TextRange(5, 9))
        applyFormat(state, '*')
        assertEquals("say loud now", state.text.toString())
    }

    @Test
    fun `seeding replaces the whole field and places the caret at the end`() {
        val state = TextFieldState()
        val seed = "half a sentence"
        state.edit {
            replace(0, length, seed)
            selection = TextRange(seed.length)
        }
        assertEquals(seed, state.text.toString())
        assertEquals(TextRange(seed.length), state.selection)
    }

    @Test
    fun `seeding an already non-empty field replaces it rather than appending`() {
        val state = TextFieldState("stale", TextRange(5))
        val seed = ""
        state.edit {
            replace(0, length, seed)
            selection = TextRange(seed.length)
        }
        assertTrue(state.text.isEmpty(), "a send elsewhere empties this composer too")
    }

    @Test
    fun `clearing the composer after a send leaves it empty with a collapsed caret`() {
        val state = TextFieldState("just sent this", TextRange(15))
        state.clearText()
        assertTrue(state.text.isEmpty())
        assertEquals(TextRange.Zero, state.selection)
    }
}
