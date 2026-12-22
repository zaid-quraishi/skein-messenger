package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class RowMarkActionTest {

    @Test
    fun `the menu verb follows unread and the flag`() {
        assertEquals(MarkAction.MarkUnread, markAction(unread = 0, markedUnread = 0))
        assertEquals(MarkAction.MarkRead, markAction(unread = 3, markedUnread = 0))
        assertEquals(MarkAction.MarkRead, markAction(unread = 0, markedUnread = 1))
        assertEquals(MarkAction.MarkRead, markAction(unread = 3, markedUnread = 1))
    }

    @Test
    fun `the row shows the number, else the dot, else nothing`() {
        assertEquals(RowIndicator.None, rowIndicator(unread = 0, markedUnread = 0))
        assertEquals(RowIndicator.Count(3), rowIndicator(unread = 3, markedUnread = 0))
        assertEquals(RowIndicator.Dot, rowIndicator(unread = 0, markedUnread = 1))
        assertEquals(RowIndicator.Count(3), rowIndicator(unread = 3, markedUnread = 1))
    }
}
