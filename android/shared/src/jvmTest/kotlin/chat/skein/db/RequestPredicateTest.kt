package chat.skein.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The message-request gate, where this client actually enforces it: in SQL.
 *
 * "Request rows leave the main list and every unread count" is a claim about `chatList`, which
 * is read by nine surfaces — the chat list's four tabs (and the Unread chip's count), the
 * Archived destination, the locked list, search's Conversations section, the `in:` picker and
 * the forward picker.
 */
class RequestPredicateTest {

    @Test
    fun `a request is in no tab, in no unread count, and in the Requests destination`() {
        val store = store()
        store.conversation("ordinary", unread = 2)
        store.conversation("asks", unread = 3, request = 1)

        assertEquals(listOf("ordinary"), store.list(), "a request leaves the main list")
        assertEquals(listOf("asks"), store.list(requests = 1), "…and is reachable through the same statement, flipped")
        assertEquals(1, store.requests(), "the destination row's count is people, not messages")
        assertEquals(
            1,
            store.unreadChats(),
            "the Unread count holds the ordinary conversation only — a request makes no number move",
        )
    }

    /**
     * Every OTHER argument of `chatList` still excludes requests, which is what "leaves the
     * main list" has to mean: the Unread tab, a folder and the Archived destination are the
     * same statement with different arguments, so a request that reappeared in one of them
     * would be back on the chat list by another door.
     *
     * A request filed in a folder or archived is a gesture the product OFFERS — see the case
     * below, which is the other half of this one.
     */
    @Test
    fun `no tab argument brings a request back`() {
        val store = store()
        store.conversation("unread", unread = 3, request = 1)
        store.conversation("filed", request = 1, folderId = "7")
        store.conversation("filedAway", request = 1, archivedAt = 5_000, lastMessageAt = 1_000)

        assertEquals(emptyList(), store.list(unreadOnly = 1), "not in Unread, though it has unread messages")
        assertEquals(emptyList(), store.list(folderId = "7"), "not in a folder, though it names one")
        assertEquals(emptyList(), store.list(archived = 1), "not in Archived, though the archive predicate admits it")
    }

    /** A request is held apart from FILING, and the count IS the list. */
    @Test
    fun `an archived or filed request is still in Requests, and the count is that list`() {
        val store = store()
        store.conversation("asks", request = 1)
        store.conversation("filed", request = 1, folderId = "7")
        store.conversation("filedAway", request = 1, archivedAt = 5_000, lastMessageAt = 1_000)

        assertEquals(
            listOf("asks", "filed", "filedAway"),
            store.list(requests = 1).sorted(),
            "filing a request must not remove it from the one surface that can answer it",
        )
        assertEquals(
            3,
            store.requests(),
            "the destination's number and the destination's list are one source",
        )
    }

    /**
     * The verbatim contract, through the delta's own upsert.
     *
     * An absence on the wire is how the server says "answered", so the row has to come back
     * into the list and the unread count on the next delta after somebody replies. A COALESCE
     * guard on these two columns would pass every assertion in the test above and fail this
     * one — which is the whole reason it is a separate case rather than one more line up
     * there.
     */
    @Test
    fun `an answered request returns to the list and the unread count`() {
        val store = store()
        store.conversation("asks", unread = 3, request = 1)
        assertEquals(emptyList(), store.list())

        store.conversation("asks", unread = 3, request = 0)

        assertEquals(listOf("asks"), store.list(), "an accepted request is an ordinary conversation")
        assertEquals(1, store.unreadChats(), "and it counts as unread again")
        assertEquals(0, store.requests(), "and the destination empties")
    }

    /**
     * `pending` is the REQUESTER's side and hides nothing.
     *
     * The two columns are read by two different surfaces — `request` by the chat list,
     * `pending` by one line under the conversation header — and confusing them would take the
     * requester's own outgoing conversation off their own chat list, which is a conversation
     * they started.
     */
    @Test
    fun `pending is not request and hides nothing`() {
        val store = store()
        store.conversation("iAsked", unread = 0, pending = 1)

        assertEquals(listOf("iAsked"), store.list(), "a conversation I started stays in my list while they think about it")
        assertEquals(0, store.requests())
    }

    private fun store() = Store(SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create)))

    private class Store(val db: SkeinDb) {
        fun list(archived: Long = 0, folderId: String? = null, unreadOnly: Long = 0, requests: Long = 0): List<String> =
            db.conversationQueries.chatList(ME, archived, folderId, unreadOnly, requests, 100).executeAsList().map { it.id }

        /** The Unread chip's number: the Unread tab's rows, counted. */
        fun unreadChats(): Int = list(unreadOnly = 1).size

        /**
         * The destination row's number, computed the way
         * `ConversationRepository.requestCountFlow` computes it: the requests LIST, counted.
         *
         * There is no `requestCount` statement any more, and this helper is where that shows.
         * While there was one it was a second predicate for the same question — no lock
         * filter, and, before the arm this file now fences, a different archive rule — which
         * is exactly how a count and a list come to disagree.
         */
        fun requests(): Int = list(requests = 1).size

        fun conversation(
            id: String,
            unread: Long = 0,
            request: Long = 0,
            pending: Long = 0,
            folderId: String? = null,
            archivedAt: Long? = null,
            lastMessageAt: Long? = 1_000,
        ) {
            db.conversationQueries.upsertConversation(
                id = id, type = "dm", title = null, avatarUrl = null, lastSeq = unread, lastRev = 0,
                lastMessageAt = lastMessageAt, preview = null, senderId = null,
                memberCount = null, minReadSeq = null, minDeliveredSeq = null,
                folderId = folderId, archivedAt = archivedAt, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = request, pending = pending,
            )
            db.participantQueries.upsertParticipant(
                cid = id,
                userId = ME,
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
        }
    }

    private companion object {
        const val ME = "me"
    }
}
