package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The composer field's half of the cross-device draft: the field follows the row, and focus is
 * what stops it.
 *
 * State-level against [composerSeedFor] rather than against `ConversationScreen`, on the
 * standing rule `ComposerTypingTest` and `PresencePresentationTest` record: this project has no
 * Compose UI test rig, and this is a value the screen computes and then obeys — `DraftEffects`
 * seeds exactly what this function answers and leaves the field alone when it answers null.
 */
class ComposerSeedTest {

    private data class Case(val name: String, val stored: String?, val field: String, val focused: Boolean, val expected: String?)

    @Test
    fun `what the field must hold when the row moves, every arm of it`() {
        assertEquals(CASE_CENSUS, CASES.size, "grow the census with the table, or the matrix stops being one")

        CASES.forEach { c ->
            assertEquals(c.expected, composerSeedFor(c.stored, c.field, c.focused), c.name)
        }
    }

    /**
     * The two pairs the fix exists for, walked rather than tabulated, because what matters
     * about them is that FOCUS is the only difference between the two halves.
     *
     * `edited` cannot be that difference: it is sticky for the whole visit, so it answers the
     * question *"has this user ever typed here"* when the question is *"are they typing here
     * now"*. `DraftSync.decide` refuses to touch a focused conversation's ROW for the same
     * reason, so on the blurred half the store and the field move together, and on the focused
     * half neither moves at all.
     */
    @Test
    fun `a blurred composer follows the row and a focused one is left alone`() {
        // The user typed here at some point, so `edited` is true and stays true. It is not
        // what decides either of these.
        assertEquals(
            "from the laptop",
            composerSeedFor(stored = "from the laptop", field = "what I started", focused = false),
            "a newer draft reaches the field, or the next keystroke restamps the stale text over it",
        )
        assertEquals(
            null,
            composerSeedFor(stored = "from the laptop", field = "what I started", focused = true),
            "and never under the user's thumb",
        )

        assertEquals(
            "",
            composerSeedFor(stored = null, field = "the message I just sent", focused = false),
            "a send elsewhere empties this composer too",
        )
        assertEquals(
            null,
            composerSeedFor(stored = null, field = "still writing this", focused = true),
            "and a focused composer is never emptied either",
        )
    }

    private companion object {
        /** Grown by hand, and the count below with it. */
        val CASES = listOf(
            Case(
                "an empty field takes the row's draft — the screen opening over yesterday's sentence",
                stored = "half a sentence",
                field = "",
                focused = false,
                expected = "half a sentence",
            ),
            Case(
                "and takes it while FOCUSED too: there are no words to lose, and the alternative is a " +
                    "draft the user cannot see until they leave the screen",
                stored = "half a sentence",
                field = "",
                focused = true,
                expected = "half a sentence",
            ),
            Case(
                "a field already holding the row's text is nothing to do — this device's own save coming back",
                stored = "half a sentence",
                field = "half a sentence",
                focused = false,
                expected = null,
            ),
            Case(
                "the same while focused, and it is the case that keeps the caret still while the user types",
                stored = "half a sentence",
                field = "half a sentence",
                focused = true,
                expected = null,
            ),
            Case(
                "a blurred field follows the row to a newer draft",
                stored = "from the laptop",
                field = "what I started",
                focused = false,
                expected = "from the laptop",
            ),
            Case(
                "a focused one does not",
                stored = "from the laptop",
                field = "what I started",
                focused = true,
                expected = null,
            ),
            Case(
                "a blurred field empties when the row does — the send, here or on another handset",
                stored = null,
                field = "the message I just sent",
                focused = false,
                expected = "",
            ),
            Case(
                "a focused one keeps its words against that too",
                stored = null,
                field = "still writing this",
                focused = true,
                expected = null,
            ),
            Case(
                "an empty field and an empty row are already agreed",
                stored = null,
                field = "",
                focused = false,
                expected = null,
            ),
            Case(
                "and an empty STRING on the row is the same absence, not a draft of no characters",
                stored = "",
                field = "",
                focused = false,
                expected = null,
            ),
        )

        const val CASE_CENSUS = 10
    }
}
