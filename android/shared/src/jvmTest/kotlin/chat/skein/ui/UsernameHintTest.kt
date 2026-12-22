package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The username hint says what the server will accept, and keeps saying it. */
class UsernameHintTest {

    /**
     * The server's rule, transcribed. Any change here is a change the hint must answer for.
     */
    private val serverPattern = Regex("^[A-Za-z][A-Za-z0-9_]{1,28}[A-Za-z0-9]$")

    private fun serverAccepts(name: String) = serverPattern.matches(name) && !name.contains("__")

    @Test
    fun `the hint's four claims are each true of the server's pattern`() {
        // "3 to 30 characters"
        assertTrue(!serverAccepts("ab"), "two characters is refused")
        assertTrue(serverAccepts("abc"), "three is the floor the hint names")
        assertTrue(serverAccepts("a".repeat(30)), "thirty is the ceiling the hint names")
        assertTrue(!serverAccepts("a".repeat(31)), "thirty-one is refused")

        // "Letters, numbers and underscores"
        assertTrue(serverAccepts("asha_patel9"), "the three character classes the hint names")
        assertTrue(!serverAccepts("asha.patel"), "a dot is not among them")
        assertTrue(!serverAccepts("asha-patel"), "nor is a hyphen")
        assertTrue(!serverAccepts("asha patel"), "nor is a space")

        // "Start with a letter"
        assertTrue(!serverAccepts("9asha"), "a digit first is refused")
        assertTrue(!serverAccepts("_asha"), "an underscore first is refused")

        // "end with a letter or number"
        assertTrue(!serverAccepts("asha_"), "an underscore last is refused")
        assertTrue(serverAccepts("asha9"), "a digit last is fine")
    }

    /**
     * The one rule the sentence deliberately omits.
     *
     * `__` is refused by a separate `str_contains` check rather than by the pattern, and it is
     * left out of the hint on purpose: it is the rule nobody trips over — you have to type two
     * underscores in a row to meet it — and a hint long enough to carry every edge case is a
     * hint nobody reads, which costs more than the case it covers. The refusal message is the
     * right place for it.
     */
    @Test
    fun `a double underscore is refused by the server and deliberately absent from the hint`() {
        assertTrue(serverPattern.matches("asha__patel"), "the pattern alone would allow it")
        assertTrue(!serverAccepts("asha__patel"), "the separate check is what refuses it")
    }

    /**
     * The `{1,28}` is easy to misread as "up to 28 characters", which would make the hint's
     * "30" wrong by two. It is the MIDDLE of three parts — one leading letter, one trailing
     * alphanumeric — so the real bounds are 3 and 30. This is the arithmetic the sentence
     * depends on, written down where it can fail.
     */
    @Test
    fun `the quantifier bounds the middle, not the whole`() {
        assertEquals(3, "abc".length)
        assertTrue(serverAccepts("abc"), "1 leading + 1 middle + 1 trailing = 3")
        assertTrue(serverAccepts("a" + "b".repeat(28) + "c"), "1 + 28 + 1 = 30")
        assertTrue(!serverAccepts("a" + "b".repeat(29) + "c"), "1 + 29 + 1 = 31 is refused")
    }
}
