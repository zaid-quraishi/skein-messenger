package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ArchivedSummaryTest {

    private val platform = TestPlatform()
    private val db = SkeinDb(platform.sqlDriver())
    private val write = TransactionRunner(db, Dispatchers.IO)
    private val locked = MutableStateFlow<Set<String>>(emptySet())
    private val conversations = ConversationRepository(db, write, platform.clock, platform.outboxScheduler, locked) {}

    private suspend fun conversation(id: String, unread: Long = 0, archived: Boolean = true, request: Long = 0, marked: Boolean = false) =
        write.transaction {
            db.conversationQueries.upsertConversation(
                id = id, type = "dm", title = id, avatarUrl = null, lastSeq = unread, lastRev = 0,
                lastMessageAt = 1_000, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = if (archived) 2_000 else null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = request, pending = 0,
            )
            if (marked) db.conversationQueries.setMarkedUnread(1, id)
        }

    @Test
    fun `two archived chats with unread and one read gives 2`() = runTest {
        conversation("a1", unread = 3)
        conversation("a2", unread = 1)
        conversation("a3")
        conversation("active", unread = 5, archived = false)

        assertEquals(ArchivedSummary(any = true, unreadChats = 2), conversations.archivedSummaryFlow(ME).first())
    }

    @Test
    fun `no unread gives no number, and the row still shows`() = runTest {
        conversation("a1")

        assertEquals(ArchivedSummary(any = true, unreadChats = 0), conversations.archivedSummaryFlow(ME).first())
    }

    @Test
    fun `a marked archived chat counts`() = runTest {
        conversation("a1", marked = true)

        assertEquals(1, conversations.archivedSummaryFlow(ME).first().unreadChats)
    }

    @Test
    fun `a request is never counted`() = runTest {
        conversation("asks", unread = 3, request = 1)

        assertEquals(ArchivedSummary(any = false, unreadChats = 0), conversations.archivedSummaryFlow(ME).first())
    }

    @Test
    fun `a locked chat is never counted`() = runTest {
        conversation("secret", unread = 3)
        conversation("open", unread = 1)
        locked.value = setOf("secret")

        assertEquals(ArchivedSummary(any = true, unreadChats = 1), conversations.archivedSummaryFlow(ME).first())
    }

    private companion object {
        const val ME = "me"
    }
}
