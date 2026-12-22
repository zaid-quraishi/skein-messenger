package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The composer's two pure decisions: is this the user editing the text, and are they typing.
 */
class ComposerTypingTest {

    @Test
    fun `seeding a draft is not the user typing`() {
        // The seed goes into the field's state directly, so it never reaches
        // `composerEditedBy`: this is the state of the screen one composition after entry,
        // with a stored draft in it.
        assertFalse(typingSignal("half a sentence", edited = false), "opening a conversation says nothing")

        // The first keystroke is a change from what was there, and that is the whole test.
        val edited = composerEditedBy("half a sentence", "half a sentence!", edited = false)
        assertTrue(edited)
        assertTrue(typingSignal("half a sentence!", edited), "and now the peer may be told")
    }

    @Test
    fun `moving the caret or selecting a word is not typing`() {
        // Both arrive through the same `onValueChange` as a keystroke and neither changes the
        // text.
        assertFalse(composerEditedBy("half a sentence", "half a sentence", edited = false))
        assertFalse(typingSignal("half a sentence", edited = false))
    }

    @Test
    fun `a composer the user emptied is still theirs, and says so by falling silent`() {
        // Sticky: having edited once, a caret move afterwards does not un-edit the field, so
        // the debounced draft save stays armed and a deletion is stored rather than ignored.
        assertTrue(composerEditedBy("x", "x", edited = true), "the flag never goes back")
        // But blank text is not typing whatever the history, which is the falling edge that
        // posts `typing = false` — the peer's indicator clears when the composer empties.
        assertFalse(typingSignal("", edited = true))
        assertFalse(typingSignal("   \n ", edited = true), "whitespace is not composition either")
    }
}
