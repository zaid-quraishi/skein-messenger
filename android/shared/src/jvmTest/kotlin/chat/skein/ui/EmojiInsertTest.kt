package chat.skein.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals

class EmojiInsertTest {

    @Test
    fun `an emoji goes in at the caret, and the caret after it`() {
        val field = TextFieldState("ab", initialSelection = TextRange(1))
        insertAtCaret(field, "😀")
        assertEquals("a😀b", field.text.toString())
        assertEquals(TextRange(3), field.selection)
    }

    @Test
    fun `a selection is replaced`() {
        val field = TextFieldState("abc", initialSelection = TextRange(0, 2))
        insertAtCaret(field, "👍")
        assertEquals("👍c", field.text.toString())
    }

    @Test
    fun `backspace takes a whole family, or one letter`() {
        val family = "x👨‍👩‍👧"
        val field = TextFieldState(family, initialSelection = TextRange(family.length))
        backspaceCluster(field)
        assertEquals("x", field.text.toString())

        val text = TextFieldState("ab", initialSelection = TextRange(2))
        backspaceCluster(text)
        assertEquals("a", text.text.toString())
    }

    @Test
    fun `backspace keeps a surrogate pair together and a flag whole`() {
        val flag = "a🇮🇳"
        val field = TextFieldState(flag, initialSelection = TextRange(flag.length))
        backspaceCluster(field)
        assertEquals("a", field.text.toString())

        val thumbs = TextFieldState("ok👍🏽", initialSelection = TextRange("ok👍🏽".length))
        backspaceCluster(thumbs)
        assertEquals("ok", thumbs.text.toString(), "the skin tone goes with its emoji")
    }
}
