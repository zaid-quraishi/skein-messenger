package chat.skein.platform

import chat.skein.db.NewestUnread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NotificationTitleTest {

    private fun build(type: String, title: String?, peerName: String?) = assertNotNull(
        buildNotification(
            conversationId = "c1",
            type = type,
            title = title,
            peerName = peerName,
            unread = listOf(
                NewestUnread(
                    local_id = "m1", sender_id = "p", body = "hi", created_at = 1, seq = 1, type = "text",
                    att_kind = null, att_animated = null, att_borderless = null,
                ),
            ),
            unreadCount = 1,
            now = 0,
            name = { "Asha" },
        ),
    )

    @Test
    fun `a DM has no conversation title, and its content title is the person`() {
        val dm = build(type = "dm", title = null, peerName = "Asha")
        assertNull(dm.conversationTitle, "setConversationTitle(null): the name shows once")
        assertEquals("Asha", dm.title)
    }

    @Test
    fun `a group keeps its name as the conversation title`() {
        val group = build(type = "group", title = "Sunday football", peerName = null)
        assertEquals("Sunday football", group.conversationTitle)
    }
}
