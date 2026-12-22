package chat.skein.ui

import chat.skein.LockState
import chat.skein.Route
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecoyDoesNotClaimLinksTest {

    @Test
    fun `signedIn is false for the decoy and the lock screen, and true for an unlocked chat list`() {
        assertFalse(signedIn(Route.Decoy("s1"), LockState.Decoy), "a decoy session must never satisfy the shared link-claim gate")
        assertFalse(signedIn(Route.Locked, LockState.Locked), "a parked link stays parked while locked too")
        assertFalse(signedIn(Route.ChatList, LockState.Decoy), "even a mis-routed decoy claims nothing (belt and braces)")
        assertTrue(signedIn(Route.ChatList, LockState.Off), "the falsifying control: an account with no lock claims links")
        assertTrue(signedIn(Route.ChatList, LockState.Real))
    }

    @Test
    fun `a link parked while the decoy is open is neither taken nor cleared`() {
        val inbox = LinkInbox<String>()
        inbox.offer("c1")

        val claimed = inbox.claim(sessionExists = signedIn(Route.Decoy("s1"), LockState.Decoy))

        assertEquals(null, claimed, "nothing may be claimed while the route is Decoy")
        assertEquals("c1", inbox.pending.value, "and the link must still be there, waiting for a real unlock")
    }
}
