package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The rule both six-digit fields enforce, and the reason it is a function at all.
 *
 * ## This test exists because the rule was already lost once
 *
 * The emailed-code field and the PIN field each carried the same lambda —
 * `it.filter(Char::isDigit).take(CODE_LENGTH)` — written out twice. While `AuthScreen` was
 * being split into per-step composables to get back under detekt's `LongMethod` ceiling, the
 * code field's copy was dropped by the extraction. Nothing failed: the field simply began
 * accepting letters, the six-character cap truncated whatever was typed, and the server
 * refused a code that had never been a code. It was caught by reading the diff, not by a gate.
 *
 * One function, one test. A mechanical edit can still delete a call site — the compiler
 * catches that — but it can no longer delete half a rule and leave the other half looking
 * right.
 *
 * ## Why digits-only matters beyond tidiness
 *
 * Both fields are the second factor of an authentication whose attempts are COUNTED: the
 * emailed code carries `auth_codes.attempts_left`, and the PIN step's own docblock notes that
 * "too many attempts, wait" is one of the three things a person there can be told. A field
 * that accepts a character the server will reject spends one of those attempts on a typo the
 * client could have refused for free.
 */
class SixDigitsTest {

    @Test
    fun `it keeps digits, in order, and nothing else`() {
        assertEquals("123456", sixDigits("123456"))
        assertEquals("123456", sixDigits("12 34 56"), "spaces, which a paste from an email carries")
        assertEquals("123456", sixDigits("123-456"), "a hyphen, which a formatted code carries")
        assertEquals("123456", sixDigits("abc123def456"), "letters are dropped, not rejected wholesale")
        assertEquals("", sixDigits("abcdef"), "nothing but letters leaves nothing")
        assertEquals("", sixDigits(""), "empty stays empty")
    }

    @Test
    fun `it caps at six, because the field takes six`() {
        assertEquals("123456", sixDigits("1234567890"))
        assertEquals("123456", sixDigits("12345678"))
        assertEquals("12345", sixDigits("12345"), "short input is left short; the button is the gate")
    }

    /**
     * The order of the two operations is load-bearing and easy to get backwards. Filtering
     * FIRST and capping second yields the six digits a person typed; capping first would take
     * six CHARACTERS — so `"12 34 56"` would become `"12 34"` and then `"1234"`, quietly
     * losing the last two digits of a pasted code and presenting it as a wrong code.
     */
    @Test
    fun `it filters before it caps, which is the half that is easy to reverse`() {
        assertEquals("123456", sixDigits("12 34 56"))
        assertEquals("1234", "12 34 56".take(CODE_LENGTH).filter(Char::isDigit), "the wrong order, for contrast")
    }
}
