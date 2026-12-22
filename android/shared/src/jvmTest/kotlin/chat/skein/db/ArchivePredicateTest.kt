package chat.skein.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.data.ConversationRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The archive rule and the tab strip, in SQL.
 *
 * `archived ⇔ archived_at IS NOT NULL`.
 */
class ArchivePredicateTest {

    // --- the predicate, exhaustively ---------------------------------------

    /**
     * Every combination of `archived_at` NULL/set against `last_message_at` NULL/before/equal/
     * after, and the property is exactly one list: the two arms partition the store, so a
     * conversation can neither be in both (rendered twice) nor in neither (rendered nowhere).
     */
    @Test
    fun `every archived_at and last_message_at combination lands in exactly one list`() {
        val db = seeded()
        val cases = listOf(
            // id archived_at last_message_at archived?
            Case("a-null-null", null, null, archived = false),
            Case("a-null-msg", null, 5_000, archived = false),
            Case("a-set-null", 5_000, null, archived = true),
            Case("a-set-before", 5_000, 4_000, archived = true),
            Case("a-set-equal", 5_000, 5_000, archived = true),
            Case("a-set-after", 5_000, 6_000, archived = true),
        )
        cases.forEach { db.conversation(it.id, archivedAt = it.archivedAt, lastMessageAt = it.lastMessageAt) }

        val active = db.tab(archived = false).map { it.id }.toSet()
        val archived = db.tab(archived = true).map { it.id }.toSet()

        cases.forEach { case ->
            val where = if (case.archived) archived else active
            val notWhere = if (case.archived) active else archived
            assertTrue(case.id in where, "${case.id}: archived=${case.archived}")
            assertTrue(case.id !in notWhere, "${case.id}: a conversation in both lists renders twice")
            // The Kotlin twin of the SQL, which `setArchived`'s no-op probe evaluates.
            assertEquals(
                case.archived,
                ConversationRepository.isArchived(case.archivedAt),
                "${case.id}: ConversationRepository.isArchived must agree with chatList's arm",
            )
        }
        assertEquals(cases.size, active.size + archived.size, "the two arms must partition the store")
    }

    /**
     * A Saved Messages thread nobody has written in, or a group never used, archives and stays
     * findable: `last_message_at IS NULL` plays no part in the predicate any more.
     */
    @Test
    fun `an archived conversation with no messages is in the archived list and nowhere else`() {
        val db = seeded()
        db.conversation("empty", archivedAt = 5_000, lastMessageAt = null)

        assertEquals(listOf("empty"), db.tab(archived = true).map { it.id })
        assertEquals(emptyList(), db.tab(archived = false).map { it.id })
    }

    @Test
    fun `a newer message leaves an archived conversation archived`() {
        val db = seeded()
        db.conversation("c", archivedAt = 5_000, lastMessageAt = 5_000)

        db.queries.applyNew(preview = "later", senderId = "peer", at = 6_000, seq = 2, rev = 2, id = "c")

        assertEquals(listOf("c"), db.tab(archived = true).map { it.id }, "still archived")
        assertEquals(emptyList(), db.tab(archived = false).map { it.id }, "not back in All")
        assertEquals(emptyList(), db.tab(unreadOnly = true).map { it.id }, "and not in Unread, though it is unread")
        assertEquals(5_000L, db.queries.byId("c").executeAsOne().archived_at)
    }

    /**
     * The local write mirrors the server's `SetArchived`: `now()`, no `GREATEST`, and a clear
     * is NULL. An archive of a chat with no messages is not a silent no-op.
     */
    @Test
    fun `archiving writes now and un-archiving clears`() {
        val db = seeded()
        db.conversation("never-used", lastMessageAt = null)
        db.conversation("busy", lastMessageAt = 9_000)

        db.queries.setArchivedLocal(archivedAt = 5_000, id = "never-used")
        db.queries.setArchivedLocal(archivedAt = 5_000, id = "busy")

        assertEquals(5_000L, db.queries.byId("never-used").executeAsOne().archived_at)
        assertEquals(5_000L, db.queries.byId("busy").executeAsOne().archived_at, "now, even below last_message_at")
        assertEquals(listOf("busy", "never-used"), db.tab(archived = true).map { it.id })

        db.queries.setArchivedLocal(archivedAt = null, id = "busy")
        assertNull(db.queries.byId("busy").executeAsOne().archived_at)
        assertEquals(listOf("busy"), db.tab().map { it.id })
    }

    // --- the tab strip ------------------------------------------------------

    /**
     * A folder tab is `All` narrowed by one column; the tabs partition rather than overlap.
     */
    @Test
    fun `folder tabs partition the active list and never overlap`() {
        val db = seeded()
        db.conversation("in-f", folderId = "7", lastMessageAt = 3_000)
        db.conversation("in-g", folderId = "8", lastMessageAt = 2_000)
        db.conversation("unfiled", folderId = null, lastMessageAt = 1_000)

        assertEquals(listOf("in-f", "in-g", "unfiled"), db.tab().map { it.id }, "All holds every active conversation")
        assertEquals(listOf("in-f"), db.tab(folderId = "7").map { it.id })
        assertEquals(listOf("in-g"), db.tab(folderId = "8").map { it.id })
        assertEquals(emptyList(), db.tab(folderId = "9").map { it.id }, "a folder with nothing filed into it is empty, not absent")
    }

    /**
     * Unread is `last_seq - local_read_seq > 0` — computed by the chat list itself — so it is
     * derived and stored nowhere. A muted conversation with unread messages still appears
     * there, because muting governs alerting and nothing else.
     */
    @Test
    fun `Unread holds unread conversations including muted ones`() {
        val db = seeded()
        db.conversation("read", lastMessageAt = 3_000)
        db.conversation("unread", lastMessageAt = 2_000, unread = 4)
        db.conversation("muted-unread", lastMessageAt = 1_000, unread = 2)
        db.participant("muted-unread", mutedUntil = Long.MAX_VALUE)

        assertEquals(listOf("unread", "muted-unread"), db.tab(unreadOnly = true).map { it.id })
    }

    /**
     * An archived conversation appears in none of All, Unread or its folder tab. It lives
     * behind the Archived destination.
     */
    @Test
    fun `an archived conversation appears in no tab`() {
        val db = seeded()
        db.conversation("filed-and-archived", folderId = "7", lastMessageAt = 1_000, archivedAt = 5_000, unread = 3)
        db.conversation("ordinary", folderId = "7", lastMessageAt = 2_000, unread = 1)

        assertEquals(listOf("ordinary"), db.tab().map { it.id }, "not in All")
        assertEquals(listOf("ordinary"), db.tab(unreadOnly = true).map { it.id }, "not in Unread, though it is unread")
        assertEquals(listOf("ordinary"), db.tab(folderId = "7").map { it.id }, "not in its own folder's tab")
        assertEquals(listOf("filed-and-archived"), db.tab(archived = true).map { it.id }, "only behind the destination")
        assertEquals(3L, db.tab(archived = true).single().unread, "and its unread is computed where it is listed")
    }

    /**
     * One ordering rule, applied to whichever list is on screen. Pinned first, `sort_at`
     * descending, `id` as the tie-break — in every tab, including inside Archived.
     */
    @Test
    fun `every tab applies the pinned-first ordering unchanged, including inside Archived`() {
        val db = seeded()
        db.conversation("a-old", lastMessageAt = 1_000, sortAt = 1_000)
        db.conversation("b-new", lastMessageAt = 3_000, sortAt = 3_000)
        db.conversation("c-pinned", lastMessageAt = 2_000, sortAt = 2_000)
        db.participant("c-pinned", pinned = 1)
        // Two conversations at one instant, to make the id tie-break observable.
        db.conversation("d-tie", lastMessageAt = 3_000, sortAt = 3_000)

        assertEquals(listOf("c-pinned", "b-new", "d-tie", "a-old"), db.tab().map { it.id })

        db.queries.setArchivedLocal(archivedAt = 9_000, id = "c-pinned")
        db.queries.setArchivedLocal(archivedAt = 9_000, id = "a-old")
        assertEquals(
            listOf("c-pinned", "a-old"),
            db.tab(archived = true).map { it.id },
            "a pinned archived conversation is in no tab and sorts FIRST inside Archived",
        )
        assertEquals(listOf("b-new", "d-tie"), db.tab().map { it.id }, "and the active list keeps its own order")
    }

    // --- fixtures -----------------------------------------------------------

    private class Case(val id: String, val archivedAt: Long?, val lastMessageAt: Long?, val archived: Boolean)

    private class Store(val driver: JdbcSqliteDriver, val db: SkeinDb) {
        val queries get() = db.conversationQueries

        /** One `chatList` invocation per tab — the same statement with different arguments. */
        fun tab(archived: Boolean = false, folderId: String? = null, unreadOnly: Boolean = false): List<ChatList> =
            queries.chatList(ME, if (archived) 1L else 0L, folderId, if (unreadOnly) 1L else 0L, 0L, 100).executeAsList()

        fun conversation(
            id: String,
            archivedAt: Long? = null,
            lastMessageAt: Long? = null,
            folderId: String? = null,
            unread: Long = 0,
            sortAt: Long = lastMessageAt ?: 0,
        ) {
            queries.upsertConversation(
                id = id, type = "dm", title = id, avatarUrl = null, lastSeq = unread, lastRev = 0,
                lastMessageAt = lastMessageAt, preview = null, senderId = null,
                memberCount = null, minReadSeq = null, minDeliveredSeq = null,
                folderId = folderId, archivedAt = archivedAt, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = 0, pending = 0,
            )
            // `upsertConversation` derives sort_at from last_message_at; the ordering cases
            // need two rows at one instant, so it is set explicitly rather than inferred.
            driver.execute(null, "UPDATE conversation SET sort_at = $sortAt WHERE id = '$id'", 0)
        }

        fun participant(cid: String, pinned: Long = 0, mutedUntil: Long? = null) {
            db.participantQueries.upsertParticipant(
                cid = cid,
                userId = ME,
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
            if (pinned != 0L) db.participantQueries.setPinned(pinned, cid, ME)
            if (mutedUntil != null) db.participantQueries.setMuted(mutedUntil, cid, ME)
        }
    }

    private fun seeded(): Store {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create)
        return Store(driver, SkeinDb(driver))
    }

    private companion object {
        const val ME = "me"
    }
}
