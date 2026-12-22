package chat.skein.db

import app.cash.sqldelight.db.QueryResult
import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** `Search.sq`'s three triggers, against a real FTS5 table on the JVM target. */
class MessageFtsTriggerTest {

    /**
     * The insert trigger, the update trigger's edit form, and the delete trigger, on the raw
     * statements — the one place in this file where driving the SQL is right, because these
     * are what every path-level assertion below is *composed of*.
     *
     * The edit case is the pair that matters: the old form must go as the new form arrives. An
     * insert-only update trigger would leave `aubergine` findable forever beside `courgette`,
     * and a search that finds text no message contains is the same class of defect as one that
     * finds a body its author destroyed.
     */
    @Test
    fun `insert indexes, an edit replaces the old form, and a delete removes it`() = runTest {
        val c = signedIn()

        c.write.write { c.db.messageQueries.insertPending("m-1", CID, ME, null, "an aubergine risotto", 1_000) }
        assertEquals(listOf("m-1"), c.find("auberg"), "an inserted body is indexed by message_fts_ai")

        c.write.write { c.db.messageQueries.applyEdit("a courgette risotto", 2_000, 3, "m-1") }
        assertEquals(emptyList(), c.find("auberg"), "the edited-away form must be un-indexed, not merely un-joined")
        assertEquals(listOf("m-1"), c.find("courg"), "and the new form indexed")
        assertEquals(listOf("m-1"), c.find("risott"), "the unchanged half survives the delete-then-insert")

        c.write.write { c.db.messageQueries.deleteLocal("m-1") }
        assertEquals(emptyList(), c.find("courg"), "a row DELETE takes its index entry with it")
        assertEquals(0, c.indexEntries("courg"), "message_fts_ad's 'delete' command form, not a stale entry behind a dead join")
    }

    /**
     * The tombstone: an `UPDATE` setting `body = NULL, deleted_at = …` on a row that stays.
     *
     * This is the case `DELETE FROM message_fts WHERE rowid = …` cannot serve at all, and the
     * reason `Search.sq` insists on the `'delete'` command form: an external-content table
     * cannot read the old text at delete time, so the engine has to be handed it.
     */
    @Test
    fun `a tombstone UPDATE removes the body from the index while the row stays`() = runTest {
        val c = signedIn()
        c.write.write { c.db.messageQueries.insertPending("m-1", CID, ME, null, "the aubergine recipe", 1_000) }

        c.write.write { c.db.messageQueries.markDeletedLocally(5_000, "m-1") }

        assertNotNull(c.db.messageQueries.byLocalId("m-1").executeAsOneOrNull(), "the row is a tombstone, not a deletion")
        assertEquals(emptyList(), c.find("auberg"), "and its destroyed body is findable by nothing")
    }

    /**
     * `deleteByConversation` — leaving a conversation, which removes every row at once.
     *
     * The delete trigger is per-row, so this is genuinely a different assertion from the
     * single-row case: a statement-level trigger would fire once and leave the rest of the
     * conversation indexed.
     */
    @Test
    fun `deleteByConversation empties the index for that conversation and leaves others alone`() = runTest {
        val c = signedIn()
        c.write.write {
            c.db.messageQueries.insertPending("m-1", CID, ME, null, "aubergine one", 1_000)
            c.db.messageQueries.insertPending("m-2", CID, ME, null, "aubergine two", 1_001)
            c.db.messageQueries.insertPending("m-3", OTHER_CID, ME, null, "aubergine elsewhere", 1_002)
        }
        assertEquals(3, c.find("auberg").size)

        c.write.write { c.db.messageQueries.deleteByConversation(CID) }

        assertEquals(listOf("m-3"), c.find("auberg"), "every row of the removed conversation goes, and only those")
        assertEquals(1, c.indexEntries("auberg"), "one entry left in the index, not two orphans plus a survivor")
    }

    /**
     * The idempotency an external-content index depends on, and the assertion that fails if
     * `message_fts_au` is ever simplified to insert-only.
     *
     * A redelivery is the ordinary case, not an edge one: `/sync` re-serves from a cursor and
     * the socket re-delivers on resubscribe. `upsertFromServer`'s `DO UPDATE` names `body`, so
     * the update trigger fires on every redelivery — and a second `INSERT` of the same rowid
     * without the preceding `'delete'` corrupts the index. The visible symptom is one message
     * counted twice, which is what [indexEntries] counts.
     */
    @Test
    fun `the same message upserted twice through upsertFromServer is found exactly once`() = runTest {
        val c = signedIn()
        val row = wire(id = "srv-1", seq = 1, rev = 1, body = "an aubergine risotto")

        repeat(2) { c.messages.applyServerMessages(CID, listOf(row)) }

        assertEquals(listOf("srv-1"), c.find("auberg"), "one row, once — a doubled index entry is a doubled result")
        assertEquals(1, c.indexEntries("auberg"), "and the index itself holds one entry, not two the join happens to fold")
    }

    /**
     * Composing locally (`insertPending`, through `MessageRepository.send`), and the atomicity
     * assertion the rest of this section leans on.
     *
     * `send` writes the message row, the outbox row and the conversation bump in one
     * transaction, and the index write rides inside it because a trigger has no transaction of
     * its own. Asserted from both sides: the index answers while the transaction is still open
     * — no window, no later pass — and an aborted transaction leaves no index entry behind for
     * a message that does not exist.
     */
    @Test
    fun `a locally composed message is indexed inside the sending transaction`() = runTest {
        val c = signedIn()

        val clientId = c.messages.send(CID, "an aubergine risotto")
        assertEquals(listOf(clientId), c.find("auberg"))

        // The index write, observed from inside a still-open transaction: the row and its
        // entry are visible together, before any commit.
        c.write.transaction {
            c.db.messageQueries.insertPending("m-open", CID, ME, null, "a courgette gratin", 2_000)
            assertEquals(
                listOf("m-open"),
                c.find("courg"),
                "the index answers in the same transaction as the row — there is no window and no later pass",
            )
        }

        // And the other half of "one transaction": an abort takes the index entry with it.
        runCatching {
            c.write.transaction {
                c.db.messageQueries.insertPending("m-doomed", CID, ME, null, "a parsnip soup", 3_000)
                error("killed before the commit")
            }
        }
        assertNull(c.db.messageQueries.byLocalId("m-doomed").executeAsOneOrNull(), "no row")
        assertEquals(0, c.indexEntries("parsnip"), "and no orphaned index entry for a message that does not exist")
    }

    /**
     * Rewriting an unacknowledged body (`updatePendingBody`, through `MessageRepository.edit`
     * → `editUnacknowledged`) and then the acknowledgement (`upsertFromServer` promoting the
     * same row in place).
     *
     * Both on one row because they are one row's life: `local_id` never changes, so the ack
     * lands on the row the edit rewrote, and the index tracks the body through both without
     * either call site knowing the index exists.
     */
    @Test
    fun `a pending rewrite and then its acknowledgement both track the index`() = runTest {
        val c = signedIn()
        val clientId = c.messages.send(CID, "an aubergine risotto")

        c.messages.edit(clientId, "a courgette risotto")
        assertEquals(emptyList(), c.find("auberg"), "the replaced draft body is not still searchable")
        assertEquals(listOf(clientId), c.find("courg"))

        c.messages.applyServerMessages(
            CID,
            listOf(wire(id = "srv-1", clientId = clientId, senderId = ME, seq = 1, rev = 1, body = "a courgette risotto")),
        )

        assertEquals(1L, c.db.messageQueries.byLocalId(clientId).executeAsOne().seq, "the ack promoted the row in place")
        assertEquals(listOf(clientId), c.find("courg"), "and the promotion did not disturb the index")
        assertEquals(1, c.indexEntries("courg"), "one entry before the ack, one after — never two")
    }

    /**
     * A sync batch — `SyncEngine.applyBatch`, the highest-volume writer in the app.
     *
     * Driven through `syncConversation` against a scripted `/sync` so the batch really is
     * applied as one transaction by the real engine. A 200-row batch performing 200
     * trigger-driven index inserts *inside that transaction* is the arithmetic
     * `accepted-risks.md` records, and it holds only if nothing else happens per row.
     */
    @Test
    fun `a sync batch indexes every row it commits`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/sync")) json(SYNC_FIXTURE) else respondError(HttpStatusCode.NotImplemented)
        }

        c.syncEngine.syncConversation(CID)

        assertEquals(listOf("srv-102", "srv-101", "srv-100"), c.find("auberg"), "every row of the batch, newest first")
        // `srv-103` arrives with `deleted_at` set AND a body — the shape that exercises
        // `message_fts_ai`'s second guard, which nothing else in this file reaches.
        assertEquals(0, c.indexEntries("redact"), "a row that arrives already tombstoned is never indexed at all")
        assertEquals(3, c.indexEntries("auberg"), "and it is not merely absent from the join — it is absent from the index")
    }

    /**
     * A live socket frame — `EventApplier.onMsgNew`, the same `upsertFromServerInTransaction`
     * the batch uses, reached by the other route.
     *
     * Worth its own assertion rather than assumed from the batch: this is the path a message
     * takes while the user is *looking at* the search screen, and it is the write the local
     * half's Flow re-emits on.
     */
    @Test
    fun `a live msg new frame is indexed by the applier`() = runTest {
        val c = signedIn()
        // Seeded so the frame is neither first sight nor a gap: both make `onMsgNew` reach for
        // the network, which is a different path's concern and not this assertion's.
        c.messages.applyServerMessages(CID, listOf(wire(id = "srv-1", seq = 1, rev = 1, body = "the first thing")))

        c.applier.apply(SocketEvent.MsgNew(CID, wire(id = "srv-2", seq = 2, rev = 2, body = "an aubergine risotto")))

        assertEquals(listOf("srv-2"), c.find("auberg"))
    }

    /**
     * A live edit frame — `EventApplier.onMsgEdit` → `applyEdit`. Distinct from the pending
     * rewrite above because it applies to a row the server has already ordered, through a
     * different statement.
     */
    @Test
    fun `a live msg edit frame replaces the indexed form`() = runTest {
        val c = signedIn()
        c.messages.applyServerMessages(CID, listOf(wire(id = "srv-9", seq = 9, rev = 9, body = "an aubergine risotto")))

        c.applier.apply(SocketEvent.MsgEdit(CID, "srv-9", seq = 9, rev = 10, editedAt = AT, body = "a courgette risotto"))

        assertEquals(emptyList(), c.find("auberg"), "the pre-edit form is gone from the index, not merely from the row")
        assertEquals(listOf("srv-9"), c.find("courg"))
        assertEquals(1, c.indexEntries("courg"))
    }

    /** The maintenance lives in the schema, and no Kotlin call site can reach the index. */
    @Test
    fun `only the schema writes the index and Search sq offers no statement that could`() = runTest {
        val c = signedIn()

        assertEquals(
            listOf("message_fts_ad", "message_fts_ai", "message_fts_au"),
            c.strings("SELECT name FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%message_fts%' ORDER BY name"),
            "the insert, delete and update triggers ARE the maintenance — no more, and none missing",
        )

        // `$`-bearing names are the compiler's, not SQLDelight's — one lambda per statement.
        assertEquals(
            setOf("localSearch"),
            c.db.searchQueries.javaClass.declaredMethods.map { it.name }.filterNot { '$' in it }.toSet(),
            "Search.sq must generate one read and no write: an index a caller can write is an index a caller must remember to",
        )
    }

    /**
     * A tombstone is returned by no query at all, on the socket's delete path
     * (`EventApplier.onMsgDelete` → `applyDelete`).
     *
     * Three assertions, and the middle one is the one that is easy to leave out: a word that
     * appeared only in the destroyed body returns nothing, and the message is absent from a
     * query matching every other message in its conversation, and the index holds no entry at
     * all. The first alone would pass on an index that kept the entry under a different token;
     * the third distinguishes "gone from the index" from "hidden by `localSearch`'s `deleted_at
     * IS NULL`", and only the former is the privacy rule.
     */
    @Test
    fun `a socket tombstone leaves nothing findable, not by its own words and not by its neighbours`() = runTest {
        val c = signedIn()
        c.messages.applyServerMessages(
            CID,
            listOf(
                wire(id = "srv-1", seq = 1, rev = 1, body = "the recipe uses aubergine"),
                wire(id = "srv-2", seq = 2, rev = 2, body = "the recipe uses courgette"),
                wire(id = "srv-3", seq = 3, rev = 3, body = "the recipe uses parsnip"),
            ),
        )
        assertEquals(3, c.find("recipe").size, "the neighbour query matches every message in the conversation")

        c.applier.apply(SocketEvent.MsgDelete(CID, "srv-2", seq = 2, rev = 3, deletedAt = AT))

        assertEquals(emptyList(), c.find("courg"), "a word that appeared ONLY in the destroyed body finds nothing")
        assertEquals(setOf("srv-1", "srv-3"), c.find("recipe").toSet(), "and it is absent from the query that matches its neighbours")
        assertEquals(0, c.indexEntries("courg"), "no index entry survives — it is not merely filtered out by the WHERE")
    }

    /**
     * The same rule on the local delete path (`MessageRepository.delete` →
     * `markDeletedLocally`), which is the one the *author* takes: the body is destroyed on
     * this device the instant they tap Delete, before any server round trip.
     *
     * Asserted separately from the socket path on purpose — different statements reaching the
     * same trigger, and the author's own device is where "still findable for a moment" would
     * be most visible and least excusable. The never-acknowledged half takes the row itself
     * rather than tombstoning it (a third statement, `deleteLocal`) and must arrive in the
     * same place.
     */
    @Test
    fun `deleting my own message destroys its searchable text immediately, acknowledged or not`() = runTest {
        val c = signedIn()
        c.messages.applyServerMessages(
            CID,
            listOf(
                wire(id = "srv-1", clientId = "mine", senderId = ME, seq = 1, rev = 1, body = "the recipe uses courgette"),
                wire(id = "srv-2", seq = 2, rev = 2, body = "the recipe uses parsnip"),
            ),
        )

        c.messages.delete("mine")

        assertNull(c.db.messageQueries.byLocalId("mine").executeAsOne().body, "the row is a tombstone")
        assertEquals(emptyList(), c.find("courg"), "and no query reaches the text it held")
        assertEquals(listOf("srv-2"), c.find("recipe"), "including the one that matches everything else")
        assertEquals(0, c.indexEntries("courg"))

        val draft = c.messages.send(CID, "a draft mentioning aubergine")
        assertEquals(listOf(draft), c.find("auberg"))

        c.messages.delete(draft)
        assertEquals(emptyList(), c.find("auberg"), "an unsent draft the user discarded is not searchable either")
        assertEquals(0, c.indexEntries("auberg"))
    }

    // --- fixtures ---------------------------------------------------------------

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    /** `localSearch` with every optional filter off, as `local_id`s in result order. */
    private fun AppContainer.find(prefix: String): List<String> = db.searchQueries.localSearch(
        match = """"$prefix"*""",
        cid = null,
        from = null,
        after = null,
        before = null,
        hasLink = 0,
        limit = PAGE,
    ).executeAsList().map { it.local_id }

    /**
     * A count straight off `message_fts`, with no join to `message` — so it sees entries that
     * `localSearch`'s `m.deleted_at IS NULL` would have hidden, and entries orphaned from any
     * row at all. "Filtered out of the query" and "not in the index" are different states, and
     * only the second is the privacy rule; only this can tell them apart.
     */
    private fun AppContainer.indexEntries(prefix: String): Int =
        strings("""SELECT rowid FROM message_fts WHERE message_fts MATCH '"$prefix"*'""").size

    private fun AppContainer.strings(sql: String): List<String> = platform.sqlDriver().executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            val out = mutableListOf<String>()
            while (cursor.next().value) out += cursor.getString(0).orEmpty()
            QueryResult.Value(out.toList())
        },
        parameters = 0,
    ).value

    private fun wire(id: String, seq: Long, rev: Long, body: String?, clientId: String? = null, senderId: String = "peer") = WireMessage(
        id = id,
        clientId = clientId,
        senderId = senderId,
        seq = seq,
        rev = rev,
        type = "text",
        body = body,
        createdAt = AT,
    )

    private fun MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val OTHER_CID = "conv2"
        const val PAGE = 50L
        const val AT = "2026-08-09T10:00:00.000Z"

        /** Three ordinary rows and one that arrives already tombstoned. */
        val SYNC_FIXTURE = """
            {
              "v": 1,
              "t": "sync.request",
              "d": {
                "server_time": "2026-08-09T10:00:05Z",
                "batches": [
                  {
                    "cid": "conv1",
                    "messages": [
                      {"id":"srv-100","sender_id":"peer","seq":1,"rev":1,"type":"text",
                       "body":"aubergine one","created_at":"2026-08-09T10:00:00.000Z"},
                      {"id":"srv-101","sender_id":"peer","seq":2,"rev":2,"type":"text",
                       "body":"aubergine two","created_at":"2026-08-09T10:00:01.000Z"},
                      {"id":"srv-102","sender_id":"peer","seq":3,"rev":3,"type":"text",
                       "body":"aubergine three","created_at":"2026-08-09T10:00:02.000Z"},
                      {"id":"srv-103","sender_id":"peer","seq":4,"rev":4,"type":"text",
                       "body":"redacted aubergine","created_at":"2026-08-09T10:00:03.000Z",
                       "deleted_at":"2026-08-09T10:00:04.000Z"}
                    ],
                    "last_rev": 4,
                    "last_seq": 4,
                    "has_more": false
                  }
                ]
              }
            }
        """.trimIndent()
    }
}
