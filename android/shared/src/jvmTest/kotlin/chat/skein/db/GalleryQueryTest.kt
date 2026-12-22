package chat.skein.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.data.AttachmentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `Attachment.sq::conversationGallery` — the gallery's one query. */
class GalleryQueryTest {

    // --- ordering and scope --------------------------------------------------------

    /** Newest first, and one conversation's rows only. */
    @Test
    fun `a conversation's attachments come back newest first`() {
        val db = seeded()

        assertEquals(
            listOf("m-5", "m-4", "m-3", "m-2", "m-1"),
            db.gallery(kinds = ALL).map { it.local_id },
        )
        assertEquals(
            listOf("other-1"),
            db.gallery(cid = OTHER, kinds = ALL).map { it.local_id },
            "a second conversation's grid must be its own",
        )
    }

    /**
     * The projected cursor is the ordering expression, not the raw `seq`. An acknowledged row
     * projects its own `seq`; a pending one projects the sentinel the COALESCE sorts it by —
     * which is the value a pager must feed back, and the reason the column is not `m.seq`.
     */
    @Test
    fun `the projected cursor is the sort key, so a pending row carries the sentinel`() {
        val db = seeded()
        db.pending("m-pending", AttachmentKind.IMAGE)

        val rows = db.gallery(kinds = ALL)
        assertEquals("m-pending", rows.first().local_id, "a pending send sorts to the head, as it does in the flow")
        assertEquals(Long.MAX_VALUE, rows.first().sort_seq)
        assertEquals(5L, rows[1].sort_seq)
    }

    // --- the filter -----------------------------------------------------------------

    /**
     * Three groupings, not four kinds: images and video share a tab because they share a cell.
     * Asserted as a partition — every row appears in exactly one grouping — so a kind added
     * later cannot fall through all three unnoticed.
     */
    @Test
    fun `the kind filter partitions the conversation's attachments`() {
        val db = seeded()

        val visual = db.gallery(kinds = listOf(AttachmentKind.IMAGE, AttachmentKind.VIDEO)).map { it.local_id }
        val documents = db.gallery(kinds = listOf(AttachmentKind.DOCUMENT)).map { it.local_id }
        val voice = db.gallery(kinds = listOf(AttachmentKind.VOICE)).map { it.local_id }

        assertEquals(listOf("m-4", "m-3", "m-1"), visual, "images and video together, newest first")
        assertEquals(listOf("m-5", "m-2"), documents)
        assertEquals(emptyList(), voice, "an empty grouping is ordinary, not an error")

        assertEquals(
            db.gallery(kinds = ALL).map { it.local_id }.sorted(),
            (visual + documents + voice).sorted(),
            "every row belongs to exactly one grouping",
        )
    }

    // --- the two exclusions ----------------------------------------------------------

    /**
     * A tombstone leaves no entry, and the rest of the gallery is unaffected.
     *
     * The `attachment` row is left in place on purpose — that is what the delete path does —
     * so this asserts the exclusion rather than a cascade that does not exist.
     */
    @Test
    fun `a tombstoned message leaves no entry`() {
        val db = seeded()
        val before = db.gallery(kinds = ALL).map { it.local_id }

        db.messageQueries.upsertFromServer(
            localId = "m-3", serverId = "m-3", cid = CID, senderId = PEER, parentId = null,
            seq = 3, rev = 30, type = "media", body = null,
            createdAt = 3, localCreatedAt = 3, editedAt = null, deletedAt = 9_999,
        )

        assertTrue(
            db.attachmentQueries.byLocalId("m-3").executeAsOneOrNull() != null,
            "the attachment row survives the tombstone — the exclusion is the query's, not a cascade's",
        )
        assertEquals(before - "m-3", db.gallery(kinds = ALL).map { it.local_id })
    }

    /**
     * A parked row is excluded, and the clause doing it is `messagePage`'s.
     *
     * The assertion is deliberately about position as well as membership: the failure this
     * prevents is not "one extra row somewhere", it is a scheduled attachment at the top of
     * the grid, above everything the user has actually received.
     */
    @Test
    fun `a parked row is excluded, exactly as it is from the flow`() {
        val db = seeded()
        val before = db.gallery(kinds = ALL).map { it.local_id }

        db.parkedWithAttachment("m-parked", AttachmentKind.IMAGE)

        assertEquals(before, db.gallery(kinds = ALL).map { it.local_id })
        assertEquals(
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().none { it.local_id == "m-parked" },
            db.gallery(kinds = ALL).none { it.local_id == "m-parked" },
            "the two predicates are the same clause and must agree row for row",
        )
    }

    // --- the keyset --------------------------------------------------------------------

    /**
     * Two pages, with rows inserted between them, and the boundary holds.
     *
     * This is the case an `OFFSET` page fails: after two attachments arrive at the head,
     * `OFFSET 2` would start page 2 two rows too high — repeating the tail of page 1 and losing
     * two rows the user never sees.
     */
    @Test
    fun `keyset paging neither repeats nor skips when rows arrive between pages`() {
        val db = seeded()

        val first = db.gallery(kinds = ALL, limit = 2)
        assertEquals(listOf("m-5", "m-4"), first.map { it.local_id })

        // Two more attachments land while the user is looking at page 1 — the ordinary case,
        // since new messages arrive at the head of a newest-first list.
        db.message("m-6", seq = 6, kind = AttachmentKind.IMAGE)
        db.message("m-7", seq = 7, kind = AttachmentKind.DOCUMENT)

        val cursor = first.last()
        val second = db.gallery(kinds = ALL, limit = 2, beforeSeq = cursor.sort_seq, beforeId = cursor.local_id)

        assertEquals(listOf("m-3", "m-2"), second.map { it.local_id }, "starts strictly below page 1's last row")
        assertTrue(second.none { it.local_id in first.map { row -> row.local_id } }, "no row is repeated")

        val third = db.gallery(kinds = ALL, limit = 2, beforeSeq = second.last().sort_seq, beforeId = second.last().local_id)
        assertEquals(listOf("m-1"), third.map { it.local_id }, "and nothing between page 2 and the end is lost")

        // The walk covers every row that existed when it began, once each — which is the whole
        // property, stated as a set rather than as three separate list assertions.
        assertEquals(
            listOf("m-1", "m-2", "m-3", "m-4", "m-5"),
            (first + second + third).map { it.local_id }.sorted(),
        )
    }

    /**
     * The tie-break is load-bearing, and pending rows are where it is reachable: they all
     * share the sentinel sort key, so without `m.local_id` in both the `ORDER BY` and the
     * cursor comparison a page boundary inside them would repeat or lose a row.
     */
    @Test
    fun `the local_id tie-break pages through rows sharing a sort key`() {
        val db = SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create))
        db.conversationQueries.insertStubIfAbsent(CID, "dm")
        listOf("p-a", "p-b", "p-c").forEach { db.pending(it, AttachmentKind.IMAGE) }

        val walked = mutableListOf<String>()
        var cursor: Pair<Long, String>? = null
        repeat(3) {
            val page = db.gallery(kinds = ALL, limit = 1, beforeSeq = cursor?.first, beforeId = cursor?.second)
            assertEquals(1, page.size)
            walked += page.first().local_id
            cursor = page.first().sort_seq to page.first().local_id
        }

        assertEquals(listOf("p-c", "p-b", "p-a"), walked, "descending on the tie-break, each row exactly once")
        assertEquals(
            emptyList(),
            db.gallery(kinds = ALL, limit = 1, beforeSeq = cursor?.first, beforeId = cursor?.second).map { it.local_id },
            "and the walk ends rather than looping on the last row",
        )
    }

    // --- fixtures ------------------------------------------------------------------------

    private fun SkeinDb.gallery(
        cid: String = CID,
        kinds: Collection<String>,
        limit: Long = 50,
        beforeSeq: Long? = null,
        beforeId: String? = null,
    ) = attachmentQueries.conversationGallery(cid, kinds, beforeSeq, beforeId, limit).executeAsList()

    /**
     * A conversation with five acknowledged attachments — three visual, two documents — and
     * one attachment in a second conversation, so the `conversation_id` filter has something
     * to exclude rather than being vacuously satisfied.
     */
    private fun seeded(): SkeinDb {
        val db = SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create))
        db.conversationQueries.insertStubIfAbsent(CID, "dm")
        db.conversationQueries.insertStubIfAbsent(OTHER, "dm")
        db.message("m-1", seq = 1, kind = AttachmentKind.IMAGE)
        db.message("m-2", seq = 2, kind = AttachmentKind.DOCUMENT)
        db.message("m-3", seq = 3, kind = AttachmentKind.VIDEO)
        db.message("m-4", seq = 4, kind = AttachmentKind.IMAGE)
        db.message("m-5", seq = 5, kind = AttachmentKind.DOCUMENT)
        db.message("other-1", seq = 1, kind = AttachmentKind.IMAGE, cid = OTHER)
        return db
    }

    private fun SkeinDb.message(localId: String, seq: Long, kind: String, cid: String = CID) {
        messageQueries.upsertFromServer(
            localId = localId, serverId = localId, cid = cid, senderId = PEER, parentId = null,
            seq = seq, rev = seq, type = AttachmentKind.messageType(kind), body = null,
            createdAt = seq, localCreatedAt = seq, editedAt = null, deletedAt = null,
        )
        attachmentQueries.upsertFromServer(
            localId = localId, serverId = "att-$localId", kind = kind, mime = "application/octet-stream",
            size = 1_024, width = null, height = null, durationMs = null, blurhash = null,
            filename = if (kind == AttachmentKind.DOCUMENT) "$localId.pdf" else null, evicted = 0,
            animated = 0, borderless = 0,
        )
    }

    /** This device's own unacknowledged send: `seq` NULL, `scheduled_at` NULL — not parked. */
    private fun SkeinDb.pending(localId: String, kind: String) {
        messageQueries.insertPendingMedia(localId, CID, ME, null, AttachmentKind.messageType(kind), null, 9_000)
        attachmentQueries.insertLocal(
            localId = localId, kind = kind, mime = "image/jpeg", size = 512,
            width = null, height = null, durationMs = null, blurhash = null,
            localPath = "/outbox/$localId", thumbPath = null, animated = 0, borderless = 0,
        )
    }

    /** A scheduled send: `seq` NULL and `scheduled_at` set — which is what parked means. */
    private fun SkeinDb.parkedWithAttachment(localId: String, kind: String) {
        messageQueries.insertPendingScheduled(localId, CID, ME, null, null, 9_000, 99_999)
        attachmentQueries.insertLocal(
            localId = localId, kind = kind, mime = "image/jpeg", size = 512,
            width = null, height = null, durationMs = null, blurhash = null,
            localPath = "/outbox/$localId", thumbPath = null, animated = 0, borderless = 0,
        )
    }

    private companion object {
        const val CID = "conv-gallery"
        const val OTHER = "conv-other"
        const val PEER = "ravi"
        const val ME = "me"
        val ALL = listOf(AttachmentKind.IMAGE, AttachmentKind.VIDEO, AttachmentKind.DOCUMENT, AttachmentKind.VOICE)
    }
}
