package chat.skein.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The parked predicate, on every statement it lives in. */
class ParkedRowTest {

    @Test
    fun `a parked row is in the pending strip and in none of the three flow queries`() {
        val (driver, db) = seeded()
        park(driver, parent = ROOT)
        queue(driver)

        assertEquals(
            listOf("srv-3", "srv-2", "srv-1"),
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().map { it.local_id },
            "a parked row must not render in the flow — it would sort to the TOP, not the end",
        )
        assertEquals(
            listOf("srv-1"),
            db.messageQueries.threadPage(CID, ROOT).executeAsList().map { it.local_id },
            "nor at the end of the thread it replies to",
        )
        assertEquals(
            emptyList(),
            search(db, TERM).map { it.local_id },
            "nor in local search — this is the C10 set-equality protection",
        )

        val strip = db.messageQueries.scheduledStrip(CID).executeAsList()
        assertEquals(listOf(PARKED), strip.map { it.local_id }, "and it must be in the strip, exactly once")
        assertEquals(SCHEDULED_AT, strip.single().scheduled_at)
        assertEquals(
            "queued",
            strip.single().outbox_state,
            "the strip's outbox join is messagePage's, so an undispatched park shows the same pending indicator",
        )
    }

    /**
     * Promotion, with no other call in between — which is the whole assertion. The promoted
     * message arrives carrying the same `client_id`, so it upserts onto the row that already
     * has `scheduled_at` set, and the compound predicate is what moves it from the strip's
     * query to the flow's with no event, no removal call and no reconciliation.
     */
    @Test
    fun `promotion moves the row from the strip to the flow with no other call in between`() {
        val (driver, db) = seeded()
        park(driver, parent = ROOT)

        db.messageQueries.upsertFromServer(
            localId = PARKED, serverId = "srv-9", cid = CID, senderId = ME, parentId = ROOT,
            seq = 4, rev = 4, type = "text", body = BODY, createdAt = 9_000,
            localCreatedAt = 9_999, editedAt = null, deletedAt = null,
        )

        assertTrue(
            PARKED in db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().map { it.local_id },
            "a promoted message is an ordinary message and belongs in the flow",
        )
        assertTrue(PARKED in db.messageQueries.threadPage(CID, ROOT).executeAsList().map { it.local_id })
        assertEquals(listOf(PARKED), search(db, TERM).map { it.local_id })
        assertEquals(
            emptyList(),
            db.messageQueries.scheduledStrip(CID).executeAsList().map { it.local_id },
            "and it must have left the strip — the two WHERE clauses are exact complements",
        )

        assertEquals(
            SCHEDULED_AT,
            db.messageQueries.byLocalId(PARKED).executeAsOne().scheduled_at,
            "upsertFromServer must stay inert: nothing clears scheduled_at, and the compound predicate is why " +
                "it does not have to",
        )
    }

    @Test
    fun `a parked body is indexed at compose time and becomes findable only at promotion`() {
        val (driver, db) = seeded()
        park(driver, parent = null)

        assertEquals(
            1,
            indexEntries(driver, TERM),
            "the FTS trigger indexes a parked body the moment it is written — the exclusion cannot live in the trigger",
        )
        assertEquals(
            emptyList(),
            search(db, TERM).map { it.local_id },
            "so localSearch's clause is the only thing keeping the server's search result set and this one equal",
        )

        db.messageQueries.upsertFromServer(
            localId = PARKED, serverId = "srv-9", cid = CID, senderId = ME, parentId = null,
            seq = 4, rev = 4, type = "text", body = BODY, createdAt = 9_000,
            localCreatedAt = 9_999, editedAt = null, deletedAt = null,
        )

        assertEquals(
            listOf(PARKED),
            search(db, TERM).map { it.local_id },
            "and a promoted message is findable with no re-index — upsertFromServer's DO UPDATE names body",
        )
    }

    @Test
    fun `newestUnread, firstUnreadSeq and the contiguity check are blind to a parked row`() {
        val (driver, db) = seeded()

        val unreadBefore = db.messageQueries.newestUnread(CID, ME, 50).executeAsList().map { it.local_id }
        val firstBefore = db.messageQueries.firstUnreadSeq(CID).executeAsOne().first_unread_seq
        val contiguityBefore = contiguity(driver)
        // Also as if the parked row were somebody else's, so the exclusion cannot be resting
        // on `sender_id != :me` alone — which it would silently be, since a user only ever
        // schedules their own messages.
        val asPeerBefore = db.messageQueries.newestUnread(CID, PEER, 50).executeAsList().map { it.local_id }

        park(driver, parent = null)

        assertEquals(unreadBefore, db.messageQueries.newestUnread(CID, ME, 50).executeAsList().map { it.local_id })
        assertEquals(firstBefore, db.messageQueries.firstUnreadSeq(CID).executeAsOne().first_unread_seq)
        assertEquals(contiguityBefore, contiguity(driver), "localContiguityCheck's own projection must not move")
        assertEquals(
            asPeerBefore,
            db.messageQueries.newestUnread(CID, PEER, 50).executeAsList().map { it.local_id },
            "newestUnread's own `seq IS NOT NULL` must carry this, not the sender filter",
        )
    }

    // --- fixtures ---------------------------------------------------------------

    /** A conversation with three acknowledged messages from the peer, `seq` 1..3. */
    private fun seeded(): Pair<SqlDriver, SkeinDb> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create)
        val db = SkeinDb(driver)
        db.conversationQueries.insertStubIfAbsent(CID, "dm")
        (1..3).forEach { seq ->
            db.messageQueries.upsertFromServer(
                localId = "srv-$seq", serverId = "srv-$seq", cid = CID, senderId = PEER, parentId = null,
                seq = seq.toLong(), rev = seq.toLong(), type = "text", body = "message $seq",
                createdAt = 1_000L * seq, localCreatedAt = 1_000L * seq, editedAt = null, deletedAt = null,
            )
        }
        return driver to db
    }

    /**
     * A parked row written the way `MessageRepository.schedule` will write it: one INSERT,
     * `scheduled_at` set, `seq` NULL, and no `bumpLocalPending`.
     */
    private fun park(driver: SqlDriver, parent: String?) {
        val parentLiteral = parent?.let { "'$it'" } ?: "NULL"
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, conversation_id, sender_id, parent_message_id, type, body,
                                local_created_at, scheduled_at)
            VALUES ('$PARKED', '$CID', '$ME', $parentLiteral, 'text', '$BODY', 9999, $SCHEDULED_AT)
            """.trimIndent(),
            0,
        )
    }

    /**
     * The `msg.send` row the park is dispatched by, so the strip's outbox join has something
     * to find.
     */
    private fun queue(driver: SqlDriver) = driver.execute(
        null,
        """
        INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
        VALUES ('msg.send', '$PARKED', '$CID', '{"type":"text","body":"$BODY"}', 'queued', 0, 0, 9999)
        """.trimIndent(),
        0,
    )

    /**
     * `localSearch` with every optional filter off, prefix-matched as the product promises.
     */
    private fun search(db: SkeinDb, prefix: String) = db.searchQueries.localSearch(
        match = "\"$prefix\"*",
        cid = null,
        from = null,
        after = null,
        before = null,
        hasLink = 0,
        limit = 50,
    ).executeAsList()

    /**
     * Straight off `message_fts`, with no join to `message` — so it sees what the query
     * filters out.
     */
    private fun indexEntries(driver: SqlDriver, prefix: String): Int = driver.executeQuery(
        identifier = null,
        sql = """SELECT rowid FROM message_fts WHERE message_fts MATCH '"$prefix"*'""",
        mapper = { cursor ->
            var n = 0
            while (cursor.next().value) n++
            QueryResult.Value(n)
        },
        parameters = 0,
    ).value

    private fun contiguity(driver: SqlDriver): List<Long?> = driver.executeQuery(
        identifier = null,
        sql = """
            SELECT count(*), max(seq), min(seq), count(DISTINCT seq), count(DISTINCT server_id)
             FROM message WHERE conversation_id = '$CID' AND seq IS NOT NULL
        """.trimIndent(),
        mapper = { cursor ->
            cursor.next()
            QueryResult.Value((0..4).map { cursor.getLong(it) })
        },
        parameters = 0,
    ).value

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val PEER = "peer"
        const val ROOT = "srv-1"

        /** The `client_id` the composing device minted — which IS the parked row's `local_id`. */
        const val PARKED = "parked-client-id"

        /** Distinctive enough that a stray match in another fixture would be an obvious bug. */
        const val TERM = "asparagus"
        const val BODY = "dinner at eight, bring the $TERM"

        /**
         * Well beyond any `local_created_at` in the fixture, so an accidental ordering match
         * cannot pass.
         */
        const val SCHEDULED_AT = 4_000_000_000L
    }
}
