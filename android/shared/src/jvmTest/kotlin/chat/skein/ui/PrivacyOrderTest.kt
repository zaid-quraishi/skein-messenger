package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PrivacyOrderTest {

    @Test
    fun `privacy draws read receipts, last seen, the PIN, the blocked list, then the relay toggle`() {
        assertEquals(
            listOf(
                PrivacyControl.ReadReceipts,
                PrivacyControl.LastSeen,
                PrivacyControl.TwoStepPin,
                PrivacyControl.AppLock,
                PrivacyControl.Blocked,
                PrivacyControl.ForceRelay,
            ),
            PRIVACY_PAGE_ORDER,
            "the phone's Privacy page and the browser's must read the same way down, app lock aside",
        )
    }

    @Test
    fun `the device's own call setting is last, below every account disclosure`() {
        assertEquals(
            PrivacyControl.ForceRelay,
            PRIVACY_PAGE_ORDER.last(),
            "the handset's setting follows the account's, under its own heading",
        )
    }

    @Test
    fun `the flipped controls precede the PIN, which precedes the blocked row`() {
        val at = { control: PrivacyControl -> PRIVACY_PAGE_ORDER.indexOf(control) }

        assertTrue(at(PrivacyControl.ReadReceipts) < at(PrivacyControl.TwoStepPin), "a toggle sits above the PIN")
        assertTrue(at(PrivacyControl.LastSeen) < at(PrivacyControl.TwoStepPin), "and so does the other one")
        assertTrue(at(PrivacyControl.TwoStepPin) < at(PrivacyControl.Blocked), "the PIN sits above the list")
    }

    @Test
    fun `the app lock sits directly between the Two-step PIN and the blocked list`() {
        val at = { control: PrivacyControl -> PRIVACY_PAGE_ORDER.indexOf(control) }

        assertEquals(at(PrivacyControl.TwoStepPin) + 1, at(PrivacyControl.AppLock), "immediately after the Two-step PIN")
        assertEquals(at(PrivacyControl.AppLock) + 1, at(PrivacyControl.Blocked), "immediately before Blocked contacts")
    }

    /**
     * Every control has exactly one place. A control missing from the order would silently
     * vanish from the page; one listed twice would be drawn twice.
     */
    @Test
    fun `every control on the page has a place in the order, and only one`() {
        assertEquals(PrivacyControl.entries.toSet(), PRIVACY_PAGE_ORDER.toSet(), "none dropped")
        assertEquals(PrivacyControl.entries.size, PRIVACY_PAGE_ORDER.size, "and none listed twice")
    }
}
