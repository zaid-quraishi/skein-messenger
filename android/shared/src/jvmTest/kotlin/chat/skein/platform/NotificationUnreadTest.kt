package chat.skein.platform

import chat.skein.AppContainer
import chat.skein.net.WireConversation
import chat.skein.net.WireMessage
import chat.skein.net.WireParticipant
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NotificationUnreadTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun tearDown() = booted.forEach { it.appScope.cancel() }

    /**
     * A fresh sign-in: the history arrives by sync, and the delta says how far I have read.
     */
    private suspend fun signedInWith(cid: String, lastSeq: Long, myRead: Long): AppContainer {
        val c = AppContainer(TestPlatform()).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.conversations.applyDelta(
            me = ME,
            users = emptyList(),
            conversations = listOf(
                WireConversation(
                    id = cid,
                    type = "dm",
                    lastSeq = lastSeq,
                    lastRev = lastSeq,
                    participants = listOf(
                        WireParticipant(userId = ME, lastReadSeq = myRead),
                        WireParticipant(userId = PEER, lastReadSeq = lastSeq),
                    ),
                ),
            ),
            removed = emptyList(),
            nextSince = null,
        )
        c.messages.applyServerMessages(
            cid,
            (1L..lastSeq).map {
                WireMessage(
                    id = "$cid-$it",
                    senderId = PEER,
                    seq = it,
                    rev = it,
                    type = "text",
                    body = "line $it",
                    createdAt = "2026-09-23T10:00:00.000Z",
                )
            },
        )
        return c
    }

    @Test
    fun `after sign-in the notification lists only messages above the server watermark and its number equals its lines`() = runTest {
        val c = signedInWith("dm1", lastSeq = 5, myRead = 3)

        val unread = c.messages.newestUnread("dm1", ME, limit = 5)
        assertEquals(listOf(5L, 4L), unread.map { it.seq }, "the three read before sign-out are not listed again")

        val row = assertNotNull(c.write.write { c.db.conversationQueries.byId("dm1").executeAsOneOrNull() })
        val content = assertNotNull(
            buildNotification(
                conversationId = "dm1",
                type = "dm",
                title = null,
                peerName = "Asha",
                unread = unread,
                unreadCount = unreadCount(row.last_seq, row.local_read_seq),
                now = 0,
                name = { "Asha" },
            ),
        )
        assertEquals(content.lines.size.toLong(), content.unreadCount, "for a text-only chat the number is the lines")
    }

    @Test
    fun `a fully read chat has no first unread, so it opens at the bottom`() = runTest {
        val c = signedInWith("dm2", lastSeq = 39, myRead = 39)

        assertNull(c.messages.firstUnreadSeq("dm2"), "B9: a fully read DM must not open at its first message")
        assertEquals(emptyList(), c.messages.newestUnread("dm2", ME).map { it.seq })
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
    }
}
