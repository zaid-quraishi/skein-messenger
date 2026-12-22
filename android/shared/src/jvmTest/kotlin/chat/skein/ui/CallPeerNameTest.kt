package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class CallPeerNameTest {

    @Test
    fun `a call to a deleted peer uses the tombstone name, not a blank title`() {
        val state = ConversationUi(peerDeleted = true, title = "")

        assertEquals(DELETED_ACCOUNT, callPeerName(state))
    }

    @Test
    fun `an ordinary peer's call still uses the title`() {
        val state = ConversationUi(peerDeleted = false, title = "Asha")

        assertEquals("Asha", callPeerName(state))
    }
}
