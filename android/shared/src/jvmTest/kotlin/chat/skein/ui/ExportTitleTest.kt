package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class ExportTitleTest {

    @Test
    fun `exporting a deleted peer's DM uses the tombstone name, not a blank title`() {
        val state = ConversationUi(peerDeleted = true, title = "")

        assertEquals(DELETED_ACCOUNT, exportTitle(state))
    }

    @Test
    fun `an ordinary conversation's export title is unchanged`() {
        val state = ConversationUi(peerDeleted = false, title = "Sunday football")

        assertEquals("Sunday football", exportTitle(state))
    }
}
