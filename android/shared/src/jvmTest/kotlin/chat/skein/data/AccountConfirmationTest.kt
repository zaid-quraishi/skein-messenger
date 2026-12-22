package chat.skein.data

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccountConfirmationTest {

    @Test
    fun `a blank username never matches, however the field is typed`() {
        assertFalse(matchesAccountConfirmation("", ""), "an empty field must not gate open on an empty username")
        assertFalse(matchesAccountConfirmation("", "  "), "whitespace is not a username either")
        assertFalse(matchesAccountConfirmation("@", ""), "typing just the @ prefix must not match a blank username")
    }

    @Test
    fun `a real username still matches exactly as before`() {
        assertTrue(matchesAccountConfirmation("asha", "asha"))
        assertTrue(matchesAccountConfirmation("@Asha", "asha"), "leading @ and case are still ignored")
        assertFalse(matchesAccountConfirmation("asha2", "asha"))
    }
}
