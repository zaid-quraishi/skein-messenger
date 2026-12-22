package chat.skein.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.data.replaceAll
import chat.skein.net.WirePoll
import chat.skein.net.WirePollOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every migration in the chain, run over the data it will actually meet: real rows in, migrate,
 * every one still there. `verifyMigrations` proves the resulting shape — it is a build failure
 * otherwise — and can prove nothing whatever about the rows. That is this file's whole job, and
 * the rows it protects are queued outbox messages the user has already been shown as pending,
 * which is what "no destructive fallback" exists for.
 *
 * This file was `androidUnitTest/…/SkeinDbRobolectricTest.kt` until schema v5 added the FTS5
 * shadow (`Search.sq`).
 */
class SkeinDbMigrationTest {
    /**
     * The version every case migrates UP to -- the app's current schema, hand-bumped, and a
     * tripwire rather than a convenience.
     *
     * It is a literal and not `SkeinDb.Schema.version` on purpose.
     */
    private val CURRENT = 23L

    private fun openDb(): SkeinDb = SkeinDb(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(SkeinDb.Schema::create))

    @Test
    fun `the schema opens and a query round-trips`() {
        val db = openDb()
        db.userQueries.upsertUser("u1", "alice", "Alice", null, null, 0L)
        val user = db.userQueries.byId("u1").executeAsOne()
        assertEquals("alice", user.username)
    }

    @Test
    fun `a sync batch lands on the pending row rather than creating a second one`() {
        val db = openDb()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")
        db.messageQueries.insertPending("cid-1", "conv1", "me", null, "hello", 500)

        val pending = db.messageQueries.byLocalId("cid-1").executeAsOne()
        assertNull(pending.seq, "seq IS NULL is the definition of pending")

        db.messageQueries.upsertFromServer(
            localId = "cid-1", serverId = "srv-7", cid = "conv1", senderId = "me", parentId = null,
            seq = 7, rev = 9, type = "text", body = "hello", createdAt = 1_000,
            localCreatedAt = 500, editedAt = null, deletedAt = null,
        )

        val rows = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(1, rows.size, "no duplicate bubble")
        assertEquals(7L, rows.single().seq)
        assertEquals("srv-7", rows.single().server_id)
    }

    @Test
    fun `a damaged redelivery cannot unlearn created_at and a stale one cannot regress the row`() {
        val db = openDb()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")

        // Sync writes the row with full server truth.
        db.messageQueries.upsertFromServer(
            localId = "cid-2", serverId = "srv-8", cid = "conv1", senderId = "peer", parentId = null,
            seq = 8, rev = 10, type = "text", body = "hello", createdAt = 2_000,
            localCreatedAt = 600, editedAt = null, deletedAt = null,
        )

        // Same rev, damaged timestamp (parseMillis returned null): must not clobber.
        db.messageQueries.upsertFromServer(
            localId = "cid-2", serverId = "srv-8", cid = "conv1", senderId = "peer", parentId = null,
            seq = 8, rev = 10, type = "text", body = "hello", createdAt = null,
            localCreatedAt = 600, editedAt = null, deletedAt = null,
        )
        assertEquals(2_000L, db.messageQueries.byLocalId("cid-2").executeAsOne().created_at)

        // The row is deleted at rev 12; a stale pre-delete frame (rev 10) is redelivered
        // afterwards. Without the rev gate its NULL deleted_at resurrects the tombstone.
        db.messageQueries.upsertFromServer(
            localId = "cid-2", serverId = "srv-8", cid = "conv1", senderId = "peer", parentId = null,
            seq = 8, rev = 12, type = "text", body = null, createdAt = 2_000,
            localCreatedAt = 600, editedAt = null, deletedAt = 3_000,
        )
        db.messageQueries.upsertFromServer(
            localId = "cid-2", serverId = "srv-8", cid = "conv1", senderId = "peer", parentId = null,
            seq = 8, rev = 10, type = "text", body = "hello", createdAt = 2_000,
            localCreatedAt = 600, editedAt = null, deletedAt = null,
        )
        val row = db.messageQueries.byLocalId("cid-2").executeAsOne()
        assertEquals(12L, row.rev, "stale rev must not regress the row")
        assertEquals(3_000L, row.deleted_at, "tombstone must survive a stale redelivery")
    }

    /**
     * The read watermark belongs to the ACK path alone. SyncEngine once rode applyAck for
     * batch counters, and because applyAck advances local_read_seq, every sync marked the
     * whole conversation read: postFor found nothing unread after a push wake, badges stayed
     * zero, and advanceRead pushed false read receipts to the peer.
     */
    @Test
    fun `sync batch counters advance the frontier without touching the read watermark`() {
        val db = openDb()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")

        db.conversationQueries.applyBatchCounters(seq = 7, rev = 7, createdAt = 1_000, id = "conv1")
        var row = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals(7L, row.last_seq)
        assertEquals(0L, row.local_read_seq, "a batch of other people's messages must never mark itself read")

        // The real ack path still advances it: you have read what you wrote.
        db.conversationQueries.applyAck(seq = 8, rev = 8, createdAt = 2_000, id = "conv1")
        row = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals(8L, row.local_read_seq)
    }

    /**
     * The v1 → v2 migration (`migrations/1.sqm`), run over the data it will actually meet.
     *
     * `verifyMigrations` already proves the migration lands on the right shape — it is a build
     * failure otherwise. What it cannot prove is that the rows survive, and this migration
     * rebuilds `message` wholesale because SQLite cannot drop a NOT NULL in place. A rebuild
     * that loses rows loses queued outbox messages the user has already been shown as pending,
     * which is precisely the failure the "no destructive fallback" rule exists to prevent. So:
     * real v1 rows in, migrate, every one still there, unacknowledged ones included.
     */
    @Test
    fun `the v1 to v2 migration preserves every message row and then accepts a null sender`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V1_SCHEMA.forEach { driver.execute(null, it, 0) }

        // An acknowledged row and an unacknowledged one (seq IS NULL *is* pending), so the
        // assertion covers the rows with the most to lose.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, seq, rev, type, body,
                                created_at, local_created_at)
            VALUES ('acked', 'srv-1', 'conv1', 'peer', 4, 6, 'text', 'hello', 1000, 900),
                   ('pending', NULL, 'conv1', 'me', NULL, NULL, 'text', 'not sent yet', NULL, 950)
            """.trimIndent(),
            0,
        )

        // To the CURRENT version, not to 2: a device still on v1 upgrades to whatever the app
        // ships today, so the honest path for "does a v1 row survive" is the whole chain of
        // migrations, and stopping at 2 would leave the generated queries selecting a column
        // that migration has not created yet. Bumped with every schema change.
        SkeinDb.Schema.migrate(driver, oldVersion = 1, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        val acked = db.messageQueries.byLocalId("acked").executeAsOne()
        assertEquals("srv-1", acked.server_id)
        assertEquals("peer", acked.sender_id)
        assertEquals(4L, acked.seq)
        assertEquals("hello", acked.body)
        assertEquals(1_000L, acked.created_at)
        assertEquals(900L, acked.local_created_at, "the pending window's ordering tie-break must survive the rebuild")

        val pending = db.messageQueries.byLocalId("pending").executeAsOne()
        assertNull(pending.seq, "an unacknowledged row must come through the rebuild still pending")
        assertEquals("not sent yet", pending.body)

        db.messageQueries.upsertFromServer(
            localId = "srv-sys", serverId = "srv-sys", cid = "conv1", senderId = null, parentId = null,
            seq = 5, rev = 7, type = "system", body = """{"k":"group_created","a":7}""", createdAt = 2_000,
            localCreatedAt = 2_000, editedAt = null, deletedAt = null,
        )
        assertNull(db.messageQueries.byLocalId("srv-sys").executeAsOne().sender_id)

        // The indexes were dropped and recreated by hand; `message_conv_seq` is what stops two
        // rows claiming one `seq`, so prove it is still enforcing rather than merely present.
        assertFailsWith<Exception>("(conversation_id, seq) must still be unique after the rebuild") {
            driver.execute(
                null,
                "INSERT INTO message(local_id, conversation_id, sender_id, seq, local_created_at) " +
                    "VALUES ('dupe', 'conv1', 'peer', 4, 1)",
                0,
            )
        }
    }

    /**
     * The v2 → v3 migration (`migrations/2.sqm`), run over the data it will actually meet.
     *
     * Unlike `1.sqm` this one rebuilds nothing — a `CREATE TABLE` and an `ALTER TABLE … ADD
     * COLUMN`, both of which SQLite does in place — so the risk it carries is different in
     * kind, not smaller.
     */
    @Test
    fun `the v2 to v3 migration preserves every message and outbox row and adds a usable attachment table`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V2_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, seq, rev, type, body,
                                created_at, local_created_at)
            VALUES ('acked', 'srv-1', 'conv1', 'peer', 4, 6, 'text', 'hello', 1000, 900),
                   ('queued', NULL, 'conv1', 'me', NULL, NULL, 'text', 'still sending', NULL, 950)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 950)
            """.trimIndent(),
            0,
        )

        // To the current version, for the reason the v1 case gives above.
        SkeinDb.Schema.migrate(driver, oldVersion = 2, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertEquals("hello", db.messageQueries.byLocalId("acked").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through still pending")
        assertNull(queued.attachment_local_id, "the new column arrives NULL on every existing row")

        // The queue row is what the "no destructive fallback" rule exists to protect: it is a
        // message the user has been told will be sent.
        val row = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, row.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, row.next_attempt_at)
        assertEquals("""{"type":"text","body":"still sending"}""", row.payload)
        assertEquals(0L, row.edited, "a send queued before v23 counts as unedited")

        // And the new table is real, not merely declared.
        db.attachmentQueries.insertLocal(
            localId = "queued", kind = "image", mime = "image/jpeg", size = 10,
            width = 2, height = 2, durationMs = null, blurhash = null,
            localPath = "/outbox/queued", thumbPath = null, animated = 0, borderless = 0,
        )
        assertEquals("image/jpeg", db.attachmentQueries.byLocalId("queued").executeAsOne().mime)

        // The partial unique index has to be enforcing, not just present: two attachments
        // claiming one server id is the shape a double-apply would produce.
        db.attachmentQueries.applyUploadResult(
            serverId = "att-1", kind = "image", mime = "image/webp", size = 9,
            width = 2, height = 2, durationMs = null, blurhash = null, filename = null,
            evicted = 0, animated = 0, borderless = 0, localId = "queued",
        )
        db.attachmentQueries.insertLocal(
            localId = "other", kind = "image", mime = "image/jpeg", size = 10,
            width = 2, height = 2, durationMs = null, blurhash = null, localPath = null, thumbPath = null,
            animated = 0, borderless = 0,
        )
        assertFailsWith<Exception>("server_id must still be unique where it is not null") {
            db.attachmentQueries.applyUploadResult(
                serverId = "att-1", kind = "image", mime = "image/webp", size = 9,
                width = 2, height = 2, durationMs = null, blurhash = null, filename = null,
                evicted = 0, animated = 0, borderless = 0, localId = "other",
            )
        }
    }

    /** The v3 → v4 migration (`migrations/3.sqm`), run over the data it will actually meet. */
    @Test
    fun `the v3 to v4 migration preserves every row with its parent and adds a usable reaction table`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V3_SCHEMA.forEach { driver.execute(null, it, 0) }

        // A root, an acknowledged reply to it, and an unacknowledged reply — the last being
        // the row with the most to lose: the user has been shown a quote chip above a bubble
        // that is still queued.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL,    4,    6,    'text', 'the question',  1000,  900),
                   ('reply',  'srv-2', 'conv1', 'me',   'srv-1', 5,    7,    'text', 'the answer',    1100, 1000),
                   ('queued', NULL,    'conv1', 'me',   'srv-1', NULL, NULL, 'text', 'still sending', NULL, 1050)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/jpeg', 10, 0, '/outbox/queued')",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 1050)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 3, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)

        val reply = db.messageQueries.byLocalId("reply").executeAsOne()
        assertEquals("srv-1", reply.parent_message_id, "an acked reply's edge must survive the index build")

        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through still pending")
        assertEquals("srv-1", queued.parent_message_id, "and still quoting what the composer showed")

        // The queue row and the staged media are what "no destructive fallback" protects.
        assertEquals("image/jpeg", db.attachmentQueries.byLocalId("queued").executeAsOne().mime)
        val row = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, row.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, row.next_attempt_at)
        assertEquals("""{"type":"text","body":"still sending"}""", row.payload)

        // And the new table is real, not merely declared. Two users, two rows.
        db.reactionQueries.upsertOne("reply", "u1", "👍")
        db.reactionQueries.upsertOne("reply", "u2", "❤️")
        assertEquals(2, db.reactionQueries.forMessage("reply").executeAsList().size)

        db.reactionQueries.upsertOne("reply", "u1", "😂")
        val rows = db.reactionQueries.forMessage("reply").executeAsList()
        assertEquals(2, rows.size, "one row per (message, user), held by the primary key")
        assertEquals("😂", rows.single { it.user_id == "u1" }.emoji)
    }

    /** The v4 → v5 migration (`migrations/4.sqm`), run over the data it will actually meet. */
    @Test
    fun `the v4 to v5 migration preserves every row and indexes the history already on the device`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V4_SCHEMA.forEach { driver.execute(null, it, 0) }

        // An acked row, an unacknowledged one, and a row already tombstoned before the upgrade
        // — the last being the one the privacy rule has to hold across.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  950, NULL),
                   ('gone',   'srv-9', 'conv1', 'peer', NULL, 5,    8,    'text', NULL,            1100, 1000, 1200)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 950)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/jpeg', 10, 0, '/outbox/queued')",
            0,
        )
        driver.execute(null, "INSERT INTO reaction(message_local_id, user_id, emoji) VALUES ('root', 'u1', '👍')", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 4, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through the migration still pending")
        assertEquals("still sending", queued.body)
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals("image/jpeg", db.attachmentQueries.byLocalId("queued").executeAsOne().mime)
        assertEquals(1, db.reactionQueries.forMessage("root").executeAsList().size)

        // The populate statement's fence: history written BEFORE the migration is findable
        // AFTER it. Prefix-matched, because that is what the product promises.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "pre-v5 history must be in the index — `4.sqm`'s INSERT … SELECT is what puts it there",
        )
        // And a message the user had already deleted stays deleted. Its body is NULL, so the
        // populate's guard skips it exactly as the insert trigger would have.
        assertEquals(emptyList(), search(db, "\"srv\"*").map { it.local_id })

        // The triggers are live from the migration onward, not merely declared.
        db.messageQueries.insertPending("fresh", "conv1", "me", null, "a brand new catalogue", 1_500)
        assertEquals(listOf("fresh"), search(db, "\"catalog\"*").map { it.local_id })

        // The tombstone path, which is the privacy half: an UPDATE, handled by
        // `message_fts_au`'s 'delete' command form, in the same statement that tombstones.
        db.messageQueries.markDeletedLocally(1_600, "fresh")
        assertEquals(
            emptyList(),
            search(db, "\"catalog\"*").map { it.local_id },
            "a tombstoned body must be findable by nothing — Search.sq's 'delete' command form",
        )
    }

    /** The v5 → v6 migration (`migrations/5.sqm`), run over the data it will actually meet. */
    @Test
    fun `the v5 to v6 migration preserves every row and carries the FTS index across the added columns`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V5_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(null, "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)", 0)
        // Inserted AFTER the triggers exist, so `message_fts` is populated the way a v5
        // device's is — by `message_fts_ai` firing on the write, not by a bulk load.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('second', 'srv-2', 'conv1', 'peer', NULL, 5,    7,    'text', 'a rejoinder',   1100,  950, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  975, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/jpeg', 10, 0, '/outbox/queued')",
            0,
        )
        driver.execute(null, "INSERT INTO reaction(message_local_id, user_id, emoji) VALUES ('root', 'u1', '👍')", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 5, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through the migration still pending")
        assertEquals("still sending", queued.body)
        assertNull(queued.scheduled_at, "the new column arrives NULL on every existing row")
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals("image/jpeg", db.attachmentQueries.byLocalId("queued").executeAsOne().mime)
        assertEquals(1, db.reactionQueries.forMessage("root").executeAsList().size)

        val conversation = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals(1_000L, conversation.last_message_at)
        assertNull(conversation.folder_id, "the new columns arrive NULL on every existing row")
        assertNull(conversation.archived_at)

        // THE CARRY-FORWARD ASSERTION. Indexed before the migration, found after it, and
        // checked by identity: a rowid renumbering would still return exactly one row.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive ALTER TABLE … ADD COLUMN",
        )
        assertEquals(
            listOf("second"),
            search(db, "\"rejoind\"*").map { it.local_id },
            "and it must survive for every row, not merely for the first",
        )

        // The triggers are still live afterwards — SQLite re-parses their bodies at run time,
        // so an added column must not have invalidated them.
        db.messageQueries.insertPending("fresh", "conv1", "me", null, "a brand new catalogue", 1_500)
        assertEquals(listOf("fresh"), search(db, "\"catalog\"*").map { it.local_id })
        db.messageQueries.markDeletedLocally(1_600, "fresh")
        assertEquals(
            emptyList(),
            search(db, "\"catalog\"*").map { it.local_id },
            "a tombstoned body must still be findable by nothing after the migration",
        )

        // And the new table is real, not merely declared — including its primary key, which is
        // what makes `replaceFoldersDelete` + `insertFolder` an idempotent whole-table replace
        // rather than an accumulate.
        db.folderQueries.insertFolder("7", "Work", 1)
        db.folderQueries.insertFolder("9", "Family", 2)
        assertEquals(listOf("Work", "Family"), db.folderQueries.foldersInOrder().executeAsList().map { it.name })
        db.folderQueries.replaceFoldersDelete()
        db.folderQueries.insertFolder("9", "Family", 1)
        assertEquals(listOf("Family"), db.folderQueries.foldersInOrder().executeAsList().map { it.name })
    }

    /**
     * The v6 → v7 migration (`migrations/6.sqm`), run over the data it will actually meet.
     *
     * The lightest migration since `3.sqm`: one `CREATE TABLE`, of an object that stands beside
     * `message` rather than touching it.
     */
    @Test
    fun `the v6 to v7 migration preserves every row and adds a usable link preview table`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V6_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, folder_id) VALUES ('conv1', 'dm', 1000, '7')",
            0,
        )
        driver.execute(null, "INSERT INTO folder(id, name, position) VALUES ('7', 'Work', 1)", 0)
        // Inserted AFTER the triggers exist, so `message_fts` is populated the way a v6
        // device's is — by `message_fts_ai` firing on the write, not by a bulk load.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('linked', 'srv-2', 'conv1', 'peer', NULL, 5,    7,    'text', 'a rejoinder',   1100,  950, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  975, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/jpeg', 10, 0, '/outbox/queued')",
            0,
        )
        driver.execute(null, "INSERT INTO reaction(message_local_id, user_id, emoji) VALUES ('root', 'u1', '👍')", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 6, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through the migration still pending")
        assertEquals("still sending", queued.body)
        assertNull(queued.scheduled_at, "the v6 column is still there and still NULL")
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals("image/jpeg", db.attachmentQueries.byLocalId("queued").executeAsOne().mime)
        assertEquals(1, db.reactionQueries.forMessage("root").executeAsList().size)
        assertEquals(listOf("Work"), db.folderQueries.foldersInOrder().executeAsList().map { it.name })
        assertEquals("7", db.conversationQueries.byId("conv1").executeAsOne().folder_id)

        // The carry-forward assertion, kept even though `6.sqm` touches neither `message` nor
        // the index: a decoupled rowid returns exactly one row and it is the wrong one, so
        // absence of an error proves nothing and identity is what is checked.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the new table",
        )
        assertEquals(listOf("linked"), search(db, "\"rejoind\"*").map { it.local_id })

        // The triggers are still live afterwards.
        db.messageQueries.insertPending("fresh", "conv1", "me", null, "a brand new catalogue", 1_500)
        assertEquals(listOf("fresh"), search(db, "\"catalog\"*").map { it.local_id })
        db.messageQueries.markDeletedLocally(1_600, "fresh")
        assertEquals(
            emptyList(),
            search(db, "\"catalog\"*").map { it.local_id },
            "a tombstoned body must still be findable by nothing after the migration",
        )

        // And the new table is real, not merely declared — reachable through `messagePage`'s
        // join, which is the only way the product ever reads it. `rev` gates the write against
        // the row's own settled rev, so the argument is the message's, not an arbitrary one.
        db.linkPreviewQueries.upsertPreview(
            localId = "linked",
            url = "https://example.com/a",
            title = "A title",
            description = "A description",
            imageUrl = "https://skein.test/link-images/k",
            rev = 7,
        )
        val page = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals("A title", page.single { it.local_id == "linked" }.lp_title)
        assertNull(page.single { it.local_id == "root" }.lp_url, "a message with no preview joins to nothing")

        // The primary key IS the one-preview-per-message rule, held by the storage engine on
        // this side exactly as `link_previews.message_id` holds it on the server's.
        db.linkPreviewQueries.upsertPreview(
            localId = "linked",
            url = "https://example.com/b",
            title = "Replaced",
            description = null,
            imageUrl = null,
            rev = 7,
        )
        val replaced = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50)
            .executeAsList().single { it.local_id == "linked" }
        assertEquals("Replaced", replaced.lp_title)
        assertNull(replaced.lp_image_url, "the upsert replaces the whole row rather than merging into it")
    }

    /** The v7 → v8 migration (`migrations/7.sqm`), run over the data it will actually meet. */
    @Test
    fun `the v7 to v8 migration preserves every row and adds the two columns and the two mirrors`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V7_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, folder_id) VALUES ('conv1', 'dm', 1000, '7')",
            0,
        )
        driver.execute(null, "INSERT INTO folder(id, name, position) VALUES ('7', 'Work', 1)", 0)
        driver.execute(
            null,
            "INSERT INTO user(id, username, display_name, avatar_url) VALUES ('peer', 'bob', 'Bob', NULL)",
            0,
        )
        // Inserted AFTER the triggers exist, so `message_fts` is populated the way a v7
        // device's is — by `message_fts_ai` firing on the write, not by a bulk load.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('linked', 'srv-2', 'conv1', 'peer', NULL, 5,    7,    'text', 'a rejoinder',   1100,  950, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  975, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/jpeg', 10, 0, '/outbox/queued')",
            0,
        )
        driver.execute(null, "INSERT INTO reaction(message_local_id, user_id, emoji) VALUES ('root', 'u1', '👍')", 0)
        driver.execute(
            null,
            "INSERT INTO link_preview(local_id, url, title, description, image_url) " +
                "VALUES ('linked', 'https://example.com/a', 'A title', 'A description', NULL)",
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 7, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through the migration still pending")
        assertEquals("still sending", queued.body)
        assertNull(queued.scheduled_at, "the v6 column is still there and still NULL")
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals(1, db.reactionQueries.forMessage("root").executeAsList().size)
        assertEquals(listOf("Work"), db.folderQueries.foldersInOrder().executeAsList().map { it.name })
        assertEquals("7", db.conversationQueries.byId("conv1").executeAsOne().folder_id)

        // THE TWO ADDED COLUMNS. Both arrive NULL on every existing row, which is the whole
        // "null is ordinary" claim held by the storage engine rather than by a renderer.
        val staged = db.attachmentQueries.byLocalId("queued").executeAsOne()
        assertEquals("image/jpeg", staged.mime, "the staged media survives the header rewrite")
        assertEquals("/outbox/queued", staged.local_path, "and still names the file the boot sweep will claim")
        assertNull(staged.filename, "the new column arrives NULL on every existing attachment")
        val peer = db.userQueries.byId("peer").executeAsOne()
        assertEquals("Bob", peer.display_name)
        assertNull(peer.about, "the new column arrives NULL on every existing user")

        // The v7 preview is still joinable, so nothing about the added joins disturbed it.
        val preMigrationPage = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals("A title", preMigrationPage.single { it.local_id == "linked" }.lp_title)

        // The carry-forward assertion, kept even though `7.sqm` touches neither `message` nor
        // the index: a decoupled rowid returns exactly one row and it is the wrong one.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the two ALTERs",
        )
        assertEquals(listOf("linked"), search(db, "\"rejoind\"*").map { it.local_id })

        // The triggers are still live afterwards.
        db.messageQueries.insertPending("fresh", "conv1", "me", null, "a brand new catalogue", 1_500)
        assertEquals(listOf("fresh"), search(db, "\"catalog\"*").map { it.local_id })
        db.messageQueries.markDeletedLocally(1_600, "fresh")
        assertEquals(
            emptyList(),
            search(db, "\"catalog\"*").map { it.local_id },
            "a tombstoned body must still be findable by nothing after the migration",
        )

        // Both columns are WRITABLE, not merely present — an added column that no statement
        // can fill is the failure `verifyMigrations` cannot see.
        db.attachmentQueries.upsertFromServer(
            localId = "root", serverId = "att-7", kind = "document", mime = "application/pdf",
            size = 2_048, width = null, height = null, durationMs = null, blurhash = null,
            filename = "invoice.pdf", evicted = 0, animated = 0, borderless = 0,
        )
        assertEquals("invoice.pdf", db.attachmentQueries.byLocalId("root").executeAsOne().filename)
        db.userQueries.upsertUser("peer", "bob", "Bob", null, "Builds things", 0L)
        assertEquals("Builds things", db.userQueries.byId("peer").executeAsOne().about)

        // And the two new tables are real, not merely declared. Presence IS the star, so a
        // star is a row, an unstar is a DELETE, and neither is a boolean.
        db.starredQueries.star("root", 1_700)
        assertTrue(db.starredQueries.isStarred("root").executeAsOne())
        val starredPage = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(1_700L, starredPage.single { it.local_id == "root" }.starred_at)
        assertNull(
            starredPage.single { it.local_id == "linked" }.starred_at,
            "an unstarred message joins to nothing",
        )
        assertEquals(
            preMigrationPage.size + 1,
            starredPage.size,
            "the LEFT JOIN adds no row and removes none — the one extra row is `fresh`, inserted above",
        )
        assertEquals(listOf("root"), db.starredQueries.starredPage(null, null, 50).executeAsList().map { it.local_id })
        db.starredQueries.unstar("root")
        assertFalse(db.starredQueries.isStarred("root").executeAsOne())
        assertEquals(
            emptyList(),
            db.starredQueries.starredPage(null, null, 50).executeAsList().map { it.local_id },
            "an unstar is a DELETE — presence is the star, so there is no row left to filter",
        )

        // The block mirror, set-and-clear and idempotent in both directions — the anti-toggle
        // property the server's own two statements have.
        db.blockQueries.upsertBlock("peer", 1_800)
        db.blockQueries.upsertBlock("peer", 1_900)
        assertTrue(db.blockQueries.isBlocked("peer").executeAsOne())
        val blocked = db.blockQueries.allBlocks().executeAsOne()
        assertEquals("peer", blocked.user_id)
        assertEquals("Bob", blocked.display_name, "the list renders offline with the name it already holds")
        db.blockQueries.deleteBlock("peer")
        db.blockQueries.deleteBlock("peer")
        assertFalse(db.blockQueries.isBlocked("peer").executeAsOne())
        assertEquals(emptyList(), db.blockQueries.allBlocks().executeAsList())
    }

    /**
     * The v8 → v9 migration (`migrations/8.sqm`), run over the data it will actually meet.
     *
     * One statement — the smallest migration in the chain — and therefore the case with the
     * least to prove and one thing that must be proved anyway.
     */
    @Test
    fun `the v8 to v9 migration preserves every row and adds a writable wallpaper column`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V8_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, draft, folder_id) VALUES ('conv1', 'dm', 1000, 'half a thought', '7')",
            0,
        )
        driver.execute(null, "INSERT INTO folder(id, name, position) VALUES ('7', 'Work', 1)", 0)
        driver.execute(
            null,
            "INSERT INTO user(id, username, display_name, avatar_url, about) VALUES ('peer', 'bob', 'Bob', NULL, 'Builds things')",
            0,
        )
        // After the triggers exist, so `message_fts` is populated the way a v8 device's is.
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  975, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )
        driver.execute(null, "INSERT INTO starred(local_id, starred_at) VALUES ('root', 1700)", 0)
        driver.execute(null, "INSERT INTO block(user_id, created_at) VALUES ('peer', 1800)", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 8, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        val queued = db.messageQueries.byLocalId("queued").executeAsOne()
        assertNull(queued.seq, "an unacknowledged row must come through the migration still pending")
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertTrue(db.starredQueries.isStarred("root").executeAsOne(), "the v8 sidecars are untouched")
        assertTrue(db.blockQueries.isBlocked("peer").executeAsOne())
        assertEquals("Builds things", db.userQueries.byId("peer").executeAsOne().about)

        // The added column, NULL on every existing row — an updating installation is drawn
        // exactly as it was until its user asks for something else.
        val conversation = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals("half a thought", conversation.draft, "the column beside it is untouched")
        assertEquals("7", conversation.folder_id)
        assertNull(conversation.wallpaper, "the new column arrives NULL on every existing conversation")

        // The carry-forward assertion, kept even though `8.sqm` names neither `message` nor
        // the index: a decoupled rowid returns exactly one row and it is the wrong one.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the ALTER",
        )
        db.messageQueries.insertPending("fresh", "conv1", "me", null, "a brand new catalogue", 1_500)
        assertEquals(listOf("fresh"), search(db, "\"catalog\"*").map { it.local_id }, "the triggers are still live")

        // WRITABLE, not merely present — and clearable, since NULL is how an override is
        // removed rather than a sentinel id meaning "none".
        db.conversationQueries.setWallpaper("sage", "conv1")
        assertEquals("sage", db.conversationQueries.byId("conv1").executeAsOne().wallpaper)
        db.conversationQueries.setWallpaper(null, "conv1")
        assertNull(db.conversationQueries.byId("conv1").executeAsOne().wallpaper)
    }

    /**
     * The v9 → v10 migration (`migrations/9.sqm`), run over the data it will actually meet.
     *
     * Two `CREATE TABLE`s and nothing else — no table rebuilt, no column added to an existing
     * one, no row moved. So the case has little to prove and, as ever, one thing that must be
     * proved anyway.
     */
    @Test
    fun `the v9 to v10 migration preserves every row and adds writable rev-gated poll tables`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V9_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, draft, wallpaper) VALUES ('conv1', 'dm', 1000, 'half a thought', 'sage')",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('root',   'srv-1', 'conv1', 'peer', NULL, 4,    6,    'text', 'the question',  1000,  900, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL,  975, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )
        driver.execute(null, "INSERT INTO starred(local_id, starred_at) VALUES ('root', 1700)", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 9, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all, since it is a message the user has been told
        // will be sent.
        assertEquals("the question", db.messageQueries.byLocalId("root").executeAsOne().body)
        assertNull(
            db.messageQueries.byLocalId("queued").executeAsOne().seq,
            "an unacknowledged row must come through the migration still pending",
        )
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertTrue(db.starredQueries.isStarred("root").executeAsOne(), "the v9 sidecars are untouched")
        assertEquals("sage", db.conversationQueries.byId("conv1").executeAsOne().wallpaper)

        // The carry-forward assertion, kept even though `9.sqm` names neither `message` nor
        // the index: a decoupled rowid returns exactly one row and it is the wrong one.
        assertEquals(
            listOf("root"),
            search(db, "\"quest\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // WRITABLE through the generated queries, and rev-gated. The stored rev is 6, so a
        // replace carrying 6 writes.
        db.pollQueries.replaceAll(
            "root",
            WirePoll(
                options = listOf(
                    WirePollOption("Chai", listOf("peer")),
                    WirePollOption("Coffee", emptyList()),
                ),
                multi = false,
                closedAt = null,
            ),
            rev = 6,
        )

        val options = db.pollQueries.pollPage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(listOf("Chai", "Coffee"), options.map { it.label })
        assertEquals(listOf(0L, 1L), options.map { it.option_idx })

        val tally = db.pollQueries.pollVotePage("peer", "conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(1, tally.size, "one option holds a vote")
        assertEquals(0L, tally.single().option_idx)
        assertEquals(1L, tally.single().c)
        // `mine` is `MAX(v.user_id = :me)`. SQLite evaluates that as its integer 0/1, but the
        // dialect types the comparison as a boolean and carries that through the aggregate, so
        // the generated column is `Boolean?` — nullable because an aggregate over no rows is
        // NULL, which this group cannot be by construction.
        assertTrue(tally.single().mine == true, "the voter is this device's user, derived and not stored")

        db.pollQueries.replaceAll("root", null, rev = 5)
        assertEquals(
            2,
            db.pollQueries.pollPage("conv1", Long.MAX_VALUE, 50).executeAsList().size,
            "a replace carrying a rev below the stored one writes nothing, in either direction",
        )
    }

    /**
     * The v10 → v11 migration (`migrations/10.sqm`): one CREATE TABLE, run over the data it
     * will meet, with the chain's standing assertions — nothing lost, FTS rowids intact — plus
     * the one thing this table exists for, proved end to end: the notifier's unread-mention
     * predicate, exercised across the read-watermark edge it is gated by.
     */
    @Test
    fun `the v10 to v11 migration preserves every row and answers the mention gate`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        V10_SCHEMA.forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, local_read_seq) VALUES ('conv1', 'dm', 1000, 3)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('read',   'srv-1', 'conv1', 'peer', NULL, 3,    3,    'text', 'seen @me',   1000,  900, NULL),
                   ('unread', 'srv-2', 'conv1', 'peer', NULL, 4,    4,    'text', 'fresh @me',  1100, 1000, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'sending',    NULL, 1075, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"sending"}', 'queued', 2, 77, 975)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 10, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost — the queue row above all.
        assertEquals(2L, db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne().attempts)
        assertEquals(
            listOf("read"),
            search(db, "\"seen\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // The gate, across the watermark edge. A mention on the READ row (seq 3 = the
        // watermark) pierces nothing; the same mention on the UNREAD row (seq 4) does.
        db.mentionQueries.insertIfCurrent("read", "me", 3)
        assertFalse(
            db.mentionQueries.mentionsMeUnread("me", "conv1").executeAsOne(),
            "a mention the user has already read must not pierce the mute",
        )
        db.mentionQueries.insertIfCurrent("unread", "me", 4)
        assertTrue(db.mentionQueries.mentionsMeUnread("me", "conv1").executeAsOne())

        // Somebody ELSE being mentioned in the unread row is not my summons.
        driver.execute(null, "DELETE FROM mention WHERE message_local_id = 'unread'", 0)
        db.mentionQueries.insertIfCurrent("unread", "somebody_else", 4)
        assertFalse(db.mentionQueries.mentionsMeUnread("me", "conv1").executeAsOne())
    }

    /**
     * The v11 → v12 migration (`migrations/11.sqm`): one CREATE TABLE, the chain's standing
     * assertions, and the pin bar's derivation proved end to end — the newest LIVE pinned
     * message wins, and a tombstoned one never surfaces.
     */
    @Test
    fun `the v11 to v12 migration preserves every row and derives the pin bar`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        (
            V10_SCHEMA +
                "CREATE TABLE mention (\n    message_local_id TEXT NOT NULL,\n    user_id          TEXT NOT NULL,\n    PRIMARY KEY (message_local_id, user_id)\n)"
            )
            .forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('old',  'srv-1', 'conv1', 'peer', NULL, 3, 3, 'text', 'older pin',   1000,  900, NULL),
                   ('new',  'srv-2', 'conv1', 'peer', NULL, 4, 4, 'text', 'newer pin',   1100, 1000, NULL),
                   ('gone', 'srv-3', 'conv1', 'peer', NULL, 5, 6, 'text', NULL,          1200, 1100, 1300)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 11, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions.
        assertEquals(
            listOf("old"),
            search(db, "\"older\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // Three pins: an older one, a newer one, and one on a TOMBSTONE (which the server
        // cannot produce — the delete transaction removes it — but the derivation must not
        // trust that from a table the sync path also writes).
        db.pinQueries.upsertIfCurrent("old", "conv1", "peer", 2_000, 3)
        db.pinQueries.upsertIfCurrent("new", "conv1", "peer", 3_000, 4)
        db.pinQueries.upsertIfCurrent("gone", "conv1", "peer", 4_000, 6)

        val bar = db.pinQueries.pinnedBar("conv1").executeAsOne()
        assertEquals("new", bar.message_local_id, "the newest LIVE pin wins; a tombstone never surfaces")
        assertEquals(4L, bar.seq)

        assertEquals(3, db.pinQueries.pinnedIds("conv1").executeAsList().size)

        db.pinQueries.deleteIfCurrent("new", 3)
        assertEquals("new", db.pinQueries.pinnedBar("conv1").executeAsOne().message_local_id, "a stale unpin writes nothing")
        db.pinQueries.deleteIfCurrent("new", 4)
        assertEquals("old", db.pinQueries.pinnedBar("conv1").executeAsOne().message_local_id)
    }

    /**
     * The v12 → v13 migration (`migrations/12.sqm`): two CREATE TABLEs, the chain's standing
     * assertions, and both card sidecars proved writable and rev-gated end to end.
     */
    @Test
    fun `the v12 to v13 migration preserves every row and adds writable rev-gated card tables`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val mentionDdl =
            "CREATE TABLE mention (\n    message_local_id TEXT NOT NULL,\n    user_id          TEXT NOT NULL,\n" +
                "    PRIMARY KEY (message_local_id, user_id)\n)"
        val pinDdl =
            "CREATE TABLE pin (\n    message_local_id TEXT    NOT NULL PRIMARY KEY,\n" +
                "    conversation_id  TEXT    NOT NULL,\n    pinned_by        TEXT    NOT NULL,\n    pinned_at        INTEGER\n)"
        (V10_SCHEMA + mentionDdl + pinDdl).forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('card', 'srv-1', 'conv1', 'peer', NULL, 3, 5, 'contact',  NULL,        1000,  900, NULL),
                   ('spot', 'srv-2', 'conv1', 'peer', NULL, 4, 2, 'location', NULL,        1100, 1000, NULL),
                   ('txt',  'srv-3', 'conv1', 'peer', NULL, 5, 5, 'text',     'plain old', 1200, 1100, NULL)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 12, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions.
        assertEquals(
            listOf("txt"),
            search(db, "\"plain\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // The cards have no read queries of their own — the page's LEFT JOINs are the read
        // path, so the assertions go through `messagePage` exactly as the renderer does.
        fun page() = db.messageQueries.messagePage("conv1", 999L, 50L)
            .executeAsList().associateBy { it.local_id }

        // The contact card's rev gate: a stale write lands nothing, the current one lands.
        db.cardQueries.upsertContactIfCurrent("card", "peer", "asha", "Asha", null, 4)
        assertEquals(null, page().getValue("card").cc_user_id, "a stale contact write lands nothing")
        db.cardQueries.upsertContactIfCurrent("card", "peer", "asha", "Asha", null, 5)
        assertEquals("Asha", page().getValue("card").cc_display_name)

        // The location's, both halves: current write lands, stale delete writes nothing.
        db.cardQueries.upsertLocationIfCurrent("spot", 12.9716, 77.5946, "Bengaluru", 2)
        assertEquals("Bengaluru", page().getValue("spot").lc_label)
        db.cardQueries.deleteLocationIfCurrent("spot", 1)
        assertEquals(77.5946, page().getValue("spot").lc_lng, "a stale location delete writes nothing")
        db.cardQueries.deleteLocationIfCurrent("spot", 2)
        assertEquals(null, page().getValue("spot").lc_lat)

        // The tombstone path answers to the SERVER id too.
        db.cardQueries.deleteContactForMessage("srv-1")
        assertEquals(null, page().getValue("card").cc_user_id)
    }

    /**
     * The v14 → v15 migration (`migrations/14.sqm`): three CREATE TABLEs, the chain's standing
     * assertions, and the sticker pieces proved end to end — the catalog mirror's
     * whole-replace pair, and the reference sidecar's three write paths.
     */
    @Test
    fun `the v14 to v15 migration preserves every row and adds the sticker tables`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val mentionDdl = """
            |CREATE TABLE mention (
            |    message_local_id TEXT NOT NULL,
            |    user_id          TEXT NOT NULL,
            |    PRIMARY KEY (message_local_id, user_id)
            |)
        """.trimMargin()
        val pinDdl = """
            |CREATE TABLE pin (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    conversation_id  TEXT    NOT NULL,
            |    pinned_by        TEXT    NOT NULL,
            |    pinned_at        INTEGER
            |)
        """.trimMargin()
        val contactDdl = """
            |CREATE TABLE contact_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    user_id          TEXT NOT NULL,
            |    username         TEXT,
            |    display_name     TEXT,
            |    avatar_url       TEXT
            |)
        """.trimMargin()
        val locationDdl = """
            |CREATE TABLE location_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    lat              REAL NOT NULL,
            |    lng              REAL NOT NULL,
            |    label            TEXT
            |)
        """.trimMargin()
        val expiryDdl = """
            |CREATE TABLE expiry (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    expires_at       INTEGER NOT NULL
            |)
        """.trimMargin()
        (V10_SCHEMA + mentionDdl + pinDdl + contactDdl + locationDdl).forEach { driver.execute(null, it, 0) }
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN disappear_seconds INTEGER", 0)
        driver.execute(null, expiryDdl, 0)

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('kept', 'srv-1', 'conv1', 'peer', NULL, 3, 5, 'text', 'still here', 1000, 900, NULL)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 14, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions.
        assertEquals(
            listOf("kept"),
            search(db, "\"still\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // The catalog mirror's whole-replace pair round-trips.
        db.stickerQueries.insertPack("p1", "moods", "Moods", 1, null, null, null)
        db.stickerQueries.insertSticker("s1", "p1", 0, 512, 512, null, 0)
        assertEquals(listOf("Moods"), db.stickerQueries.packsInOrder().executeAsList().map { it.title })
        db.stickerQueries.clearStickers()
        db.stickerQueries.clearPacks()
        assertEquals(0, db.stickerQueries.packsInOrder().executeAsList().size)

        // The reference sidecar: ungated compose write lands, the rev gate holds, and the
        // tombstone subquery answers to the server id.
        fun refOn(id: String) = db.messageQueries.messagePage("conv1", 999L, 50L)
            .executeAsList().single { it.local_id == id }.st_sticker_id
        db.stickerQueries.insertRefLocal("kept", "s1", 512, 512, null, 0)
        assertEquals("s1", refOn("kept"))
        db.stickerQueries.upsertRefIfCurrent("kept", "s2", 256, 256, null, 0, 4)
        assertEquals("s1", refOn("kept"), "a stale sticker write lands nothing")
        db.stickerQueries.upsertRefIfCurrent("kept", "s2", 256, 256, null, 0, 5)
        assertEquals("s2", refOn("kept"))
        db.stickerQueries.deleteRefForMessage("srv-1")
        assertEquals(null, refOn("kept"))
    }

    /**
     * The v15 → v16 migration (`migrations/15.sqm`): two `ALTER TABLE … ADD COLUMN`s on
     * `conversation`, the chain's standing assertions, and one property no earlier case in this
     * file has had to make — the added columns are `NOT NULL DEFAULT`, so a row that predates
     * them arrives carrying a value rather than a null.
     */
    @Test
    fun `the v15 to v16 migration preserves every row and defaults the two permission flags`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val mentionDdl = """
            |CREATE TABLE mention (
            |    message_local_id TEXT NOT NULL,
            |    user_id          TEXT NOT NULL,
            |    PRIMARY KEY (message_local_id, user_id)
            |)
        """.trimMargin()
        val pinDdl = """
            |CREATE TABLE pin (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    conversation_id  TEXT    NOT NULL,
            |    pinned_by        TEXT    NOT NULL,
            |    pinned_at        INTEGER
            |)
        """.trimMargin()
        val contactDdl = """
            |CREATE TABLE contact_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    user_id          TEXT NOT NULL,
            |    username         TEXT,
            |    display_name     TEXT,
            |    avatar_url       TEXT
            |)
        """.trimMargin()
        val locationDdl = """
            |CREATE TABLE location_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    lat              REAL NOT NULL,
            |    lng              REAL NOT NULL,
            |    label            TEXT
            |)
        """.trimMargin()
        val expiryDdl = """
            |CREATE TABLE expiry (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    expires_at       INTEGER NOT NULL
            |)
        """.trimMargin()
        val stickerDdl = listOf(
            """
            |CREATE TABLE sticker_pack (
            |    id       TEXT    NOT NULL PRIMARY KEY,
            |    key      TEXT    NOT NULL,
            |    title    TEXT    NOT NULL,
            |    position INTEGER NOT NULL
            |)
            """.trimMargin(),
            """
            |CREATE TABLE sticker (
            |    id       TEXT    NOT NULL PRIMARY KEY,
            |    pack_id  TEXT    NOT NULL,
            |    position INTEGER NOT NULL,
            |    width    INTEGER NOT NULL,
            |    height   INTEGER NOT NULL
            |)
            """.trimMargin(),
            """
            |CREATE TABLE sticker_ref (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    sticker_id       TEXT    NOT NULL,
            |    width            INTEGER NOT NULL,
            |    height           INTEGER NOT NULL
            |)
            """.trimMargin(),
        )
        (V10_SCHEMA + mentionDdl + pinDdl + contactDdl + locationDdl).forEach { driver.execute(null, it, 0) }
        // `13.sqm`'s ALTER before `14.sqm`'s tables, because `ADD COLUMN` appends physically
        // and the column order a v15 device holds is the order the migrations wrote it in.
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN disappear_seconds INTEGER", 0)
        (listOf(expiryDdl) + stickerDdl).forEach { driver.execute(null, it, 0) }

        // A group, since these two columns describe nothing else — with a draft beside them,
        // which is what proves the header rewrite left the neighbouring columns alone.
        driver.execute(
            null,
            "INSERT INTO conversation(id, type, title, last_message_at, draft) " +
                "VALUES ('g1', 'group', 'Sunday football', 1000, 'half a thought')",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('kept',   'srv-1', 'g1', 'peer', NULL, 3,    5,    'text', 'still here',    1000, 900, NULL),
                   ('queued', NULL,    'g1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL, 950, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'g1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 950)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 15, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions, the queue row above all since it
        // is a message the user has already been told will be sent.
        assertEquals("still here", db.messageQueries.byLocalId("kept").executeAsOne().body)
        assertNull(
            db.messageQueries.byLocalId("queued").executeAsOne().seq,
            "an unacknowledged row must come through the migration still pending",
        )
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals(
            listOf("kept"),
            search(db, "\"here\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the two ALTERs",
        )

        // THE DEFAULTS. Not NULL, and not each other: a pre-migration group is one every
        // member may post in whose info only admins may edit, which is what it already was.
        val migrated = db.conversationQueries.byId("g1").executeAsOne()
        assertEquals("half a thought", migrated.draft, "the column beside them is untouched")
        assertEquals(1L, migrated.members_can_send, "an existing group must not become an announcement group")
        assertEquals(0L, migrated.members_can_edit_info, "and must not hand edit-info rights to everyone either")

        // WRITABLE, not merely present — through the delta's own upsert, which is the only
        // statement in the app that ever writes them.
        fun upsert(send: Long?, editInfo: Long?) = db.conversationQueries.upsertConversation(
            id = "g1", type = "group", title = "Sunday football", avatarUrl = null,
            lastSeq = 3, lastRev = 5, lastMessageAt = 1_000, preview = null, senderId = null,
            memberCount = null, minReadSeq = null, minDeliveredSeq = null,
            folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = send, membersCanEditInfo = editInfo,
            request = 0, pending = 0,
        )

        fun flags() = db.conversationQueries.byId("g1").executeAsOne()
            .let { it.members_can_send to it.members_can_edit_info }

        upsert(send = 0, editInfo = 1)
        assertEquals(0L to 1L, flags(), "an announcement group whose members may edit its info")

        // The COALESCE contract, which is what makes the wire fields safely additive: an older
        // server's payload decodes to null on both, and null must KEEP what is stored rather
        // than reset an announcement group to open on the next poll.
        upsert(send = null, editInfo = null)
        assertEquals(0L to 1L, flags(), "a payload that says nothing about the flags changes neither")
    }

    /**
     * The v16 → v17 migration (`migrations/16.sqm`): the message-request pair.
     *
     * Two `ALTER TABLE … ADD COLUMN`s on `conversation`, so structurally this is the v15 → v16
     * case again — and the property worth asserting is the opposite of the one that case makes,
     * which is why it gets its own test rather than an extra line in that one.
     */
    @Test
    fun `the v16 to v17 migration defaults the request pair to off and writes it verbatim`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v16Schema().forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at, draft, unread_count) " +
                "VALUES ('conv1', 'dm', 1000, 'half a thought', 3)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('kept',   'srv-1', 'conv1', 'peer', NULL, 3,    5,    'text', 'still here',    1000, 900, NULL),
                   ('queued', NULL,    'conv1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL, 950, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 950)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 16, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions, the queue row above all since it
        // is a message the user has already been told will be sent.
        assertEquals("still here", db.messageQueries.byLocalId("kept").executeAsOne().body)
        assertNull(
            db.messageQueries.byLocalId("queued").executeAsOne().seq,
            "an unacknowledged row must come through the migration still pending",
        )
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(
            listOf("kept"),
            search(db, "\"here\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the two ALTERs",
        )

        // THE DEFAULTS. 0 and not NULL: an existing conversation is one its owner has been
        // reading, so the upgrade must file none of them under Requests…
        val migrated = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals("half a thought", migrated.draft, "the column beside them is untouched")
        assertEquals(0L, migrated.request, "an existing conversation must not become a request at upgrade")
        assertEquals(0L, migrated.pending)
        // …and the COLUMN is the whole of that claim now. There is no `requestCount` statement
        // any more: a second predicate for the same question is exactly how the destination's
        // number and the destination's list came to disagree, so both are one
        // `chatList(requests = 1)` and it is `RequestPredicateTest` that asserts them. This
        // file asserts the migration.

        // WRITABLE through the delta's own upsert, which is the only statement in the app that
        // ever writes them — and the row leaves the list and the badge when it becomes one.
        fun upsert(request: Long, pending: Long) = db.conversationQueries.upsertConversation(
            id = "conv1", type = "dm", title = null, avatarUrl = null,
            lastSeq = 3, lastRev = 5, lastMessageAt = 1_000, preview = null, senderId = null,
            memberCount = null, minReadSeq = null, minDeliveredSeq = null,
            folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = null, membersCanEditInfo = null,
            request = request, pending = pending,
        )

        upsert(request = 1, pending = 0)
        assertEquals(1L, db.conversationQueries.byId("conv1").executeAsOne().request)

        // THE VERBATIM CONTRACT. The server stops emitting `request` when the request is
        // answered, so the client decodes an absence to false and writes it — and the write
        // must LAND. A COALESCE guard here would pin the row under Requests permanently.
        upsert(request = 0, pending = 0)
        assertEquals(0L, db.conversationQueries.byId("conv1").executeAsOne().request, "an answered request must clear")
        assertEquals("half a thought", db.conversationQueries.byId("conv1").executeAsOne().draft, "and nothing beside it moved")

        // The other half of the pair, on the same contract: set, then cleared by an absence.
        upsert(request = 0, pending = 1)
        assertEquals(1L, db.conversationQueries.byId("conv1").executeAsOne().pending)
        upsert(request = 0, pending = 0)
        assertEquals(0L, db.conversationQueries.byId("conv1").executeAsOne().pending, "an accepted request clears the pending mark")
    }

    /**
     * A v16 device's schema: [V10_SCHEMA] plus every table and column the four migrations
     * after it added, in the order those migrations wrote them.
     *
     * The ORDER is the load-bearing part, not the contents. `ALTER TABLE … ADD COLUMN` appends
     * physically and `verifyCommonMainSkeinDbMigration` compares column order, so a starting
     * point that adds `disappear_seconds` after the two permission flags is not a v16 device —
     * it is a database no device has ever held, and a migration proved against it proves
     * nothing.
     */
    private fun v16Schema(): List<String> = V10_SCHEMA + listOf(
        "CREATE TABLE mention (message_local_id TEXT NOT NULL, user_id TEXT NOT NULL, PRIMARY KEY (message_local_id, user_id))",
        "CREATE TABLE pin (message_local_id TEXT NOT NULL PRIMARY KEY, conversation_id TEXT NOT NULL, " +
            "pinned_by TEXT NOT NULL, pinned_at INTEGER)",
        "CREATE TABLE contact_card (message_local_id TEXT NOT NULL PRIMARY KEY, user_id TEXT NOT NULL, " +
            "username TEXT, display_name TEXT, avatar_url TEXT)",
        "CREATE TABLE location_card (message_local_id TEXT NOT NULL PRIMARY KEY, lat REAL NOT NULL, " +
            "lng REAL NOT NULL, label TEXT)",
        "ALTER TABLE conversation ADD COLUMN disappear_seconds INTEGER",
        "CREATE TABLE expiry (message_local_id TEXT NOT NULL PRIMARY KEY, expires_at INTEGER NOT NULL)",
        "CREATE TABLE sticker_pack (id TEXT NOT NULL PRIMARY KEY, key TEXT NOT NULL, title TEXT NOT NULL, position INTEGER NOT NULL)",
        "CREATE TABLE sticker (id TEXT NOT NULL PRIMARY KEY, pack_id TEXT NOT NULL, position INTEGER NOT NULL, " +
            "width INTEGER NOT NULL, height INTEGER NOT NULL)",
        "CREATE TABLE sticker_ref (message_local_id TEXT NOT NULL PRIMARY KEY, sticker_id TEXT NOT NULL, " +
            "width INTEGER NOT NULL, height INTEGER NOT NULL)",
        "ALTER TABLE conversation ADD COLUMN members_can_send INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE conversation ADD COLUMN members_can_edit_info INTEGER NOT NULL DEFAULT 0",
    )

    /**
     * The v17 → v18 migration (`migrations/17.sqm`): two `ALTER TABLE … ADD COLUMN`s on
     * `conversation` — `8.sqm`'s shape twice — the chain's standing assertions, and the one
     * property the whole feature rests on: the columns arrive NULL and 0, and both are the
     * literal truth about every draft already on the device.
     */
    @Test
    fun `the v17 to v18 migration preserves every row and lands the draft stamp unset`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val sidecarDdl = listOf(
            """
            |CREATE TABLE mention (
            |    message_local_id TEXT NOT NULL,
            |    user_id          TEXT NOT NULL,
            |    PRIMARY KEY (message_local_id, user_id)
            |)
            """.trimMargin(),
            """
            |CREATE TABLE pin (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    conversation_id  TEXT    NOT NULL,
            |    pinned_by        TEXT    NOT NULL,
            |    pinned_at        INTEGER
            |)
            """.trimMargin(),
            """
            |CREATE TABLE contact_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    user_id          TEXT NOT NULL,
            |    username         TEXT,
            |    display_name     TEXT,
            |    avatar_url       TEXT
            |)
            """.trimMargin(),
            """
            |CREATE TABLE location_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    lat              REAL NOT NULL,
            |    lng              REAL NOT NULL,
            |    label            TEXT
            |)
            """.trimMargin(),
            """
            |CREATE TABLE expiry (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    expires_at       INTEGER NOT NULL
            |)
            """.trimMargin(),
            """
            |CREATE TABLE sticker_pack (
            |    id       TEXT    NOT NULL PRIMARY KEY,
            |    key      TEXT    NOT NULL,
            |    title    TEXT    NOT NULL,
            |    position INTEGER NOT NULL
            |)
            """.trimMargin(),
            """
            |CREATE TABLE sticker (
            |    id       TEXT    NOT NULL PRIMARY KEY,
            |    pack_id  TEXT    NOT NULL,
            |    position INTEGER NOT NULL,
            |    width    INTEGER NOT NULL,
            |    height   INTEGER NOT NULL
            |)
            """.trimMargin(),
            """
            |CREATE TABLE sticker_ref (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    sticker_id       TEXT    NOT NULL,
            |    width            INTEGER NOT NULL,
            |    height           INTEGER NOT NULL
            |)
            """.trimMargin(),
        )
        V10_SCHEMA.forEach { driver.execute(null, it, 0) }
        sidecarDdl.take(4).forEach { driver.execute(null, it, 0) }
        // The three `conversation` ALTERs a v16 device actually holds, in the order the
        // migrations wrote them — `13.sqm`'s before `14.sqm`'s tables, `15.sqm`'s after —
        // because `ADD COLUMN` appends physically and this file's whole contract is column
        // order.
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN disappear_seconds INTEGER", 0)
        sidecarDdl.drop(4).forEach { driver.execute(null, it, 0) }
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN members_can_send INTEGER NOT NULL DEFAULT 1", 0)
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN members_can_edit_info INTEGER NOT NULL DEFAULT 0", 0)
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN request INTEGER NOT NULL DEFAULT 0", 0)
        driver.execute(null, "ALTER TABLE conversation ADD COLUMN pending INTEGER NOT NULL DEFAULT 0", 0)

        // A draft typed on the OLD build, which is the row this migration is about.
        driver.execute(
            null,
            "INSERT INTO conversation(id, type, title, last_message_at, draft, wallpaper) " +
                "VALUES ('g1', 'group', 'Sunday football', 1000, 'half a thought', 'dusk')",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('kept',   'srv-1', 'g1', 'peer', NULL, 3,    5,    'text', 'still here',    1000, 900, NULL),
                   ('queued', NULL,    'g1', 'me',   NULL, NULL, NULL, 'text', 'still sending', NULL, 950, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'g1', '{"type":"text","body":"still sending"}', 'queued', 2, 77, 950)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 17, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions, the queue row above all since it
        // is a message the user has already been told will be sent.
        assertEquals("still here", db.messageQueries.byLocalId("kept").executeAsOne().body)
        assertNull(
            db.messageQueries.byLocalId("queued").executeAsOne().seq,
            "an unacknowledged row must come through the migration still pending",
        )
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(2L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(77L, outbox.next_attempt_at)
        assertEquals(
            listOf("kept"),
            search(db, "\"here\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the ALTER",
        )

        // THE DEFAULTS. The draft the user typed on the old build is still there, its
        // device-local neighbour is untouched, and the two new columns say what is true of it:
        // nobody stamped it, and the server has never been told it exists.
        val migrated = db.conversationQueries.byId("g1").executeAsOne()
        assertEquals("half a thought", migrated.draft, "the column beside them is untouched")
        assertEquals("dusk", migrated.wallpaper, "and so is the other device-local one")
        assertNull(migrated.draft_updated_at, "a draft this build inherited was stamped by nobody")
        assertEquals(0L, migrated.draft_synced, "and the server has never been told about it")

        fun row() = db.conversationQueries.byId("g1").executeAsOne()

        // WRITABLE, through the three statements that write them and no others.
        db.conversationQueries.applyDraft("from the laptop", 1_700L, 1L, "g1")
        assertEquals(Triple("from the laptop", 1_700L, 1L), row().let { Triple(it.draft, it.draft_updated_at, it.draft_synced) })

        // The local save MINTS its own stamp beside the text and un-syncs the row.
        db.conversationQueries.setDraft("from the laptop, and then some", 1_800L, "g1")
        assertEquals(1_800L, row().draft_updated_at, "typing dates the text it typed")
        assertEquals(0L, row().draft_synced, "and stops claiming a sync it no longer has")

        db.conversationQueries.setDraftSynced(1L, "g1", 1_700L)
        assertEquals(0L, row().draft_synced, "the row moved under the request, so the bit is not its to set")

        db.conversationQueries.setDraftSynced(1L, "g1", 1_800L)
        assertEquals(1L, row().draft_synced)
        assertEquals(1_800L, row().draft_updated_at, "an ack is not a stamp")
        assertEquals("from the laptop, and then some", row().draft, "and never writes the text back")

        // The clear is the same statement as the apply with nothing in it — a send emptied it,
        // here or on another handset — and it takes the stamp with it rather than leaving a
        // tombstone this device's clock would have to have minted.
        db.conversationQueries.applyDraft(null, null, 0L, "g1")
        assertNull(row().draft)
        assertNull(row().draft_updated_at, "a stamp for text that is gone is a stamp the next delta would read")
        assertEquals(0L, row().draft_synced)
    }

    /**
     * A v18 device's schema: [v16Schema] plus `17.sqm`'s own two `conversation` columns — the
     * SAME rule [v16Schema]'s own docblock states about order being load-bearing, one
     * migration further on.
     */
    private fun v18Schema(): List<String> = v16Schema() + listOf(
        "ALTER TABLE conversation ADD COLUMN draft_updated_at INTEGER",
        "ALTER TABLE conversation ADD COLUMN draft_synced INTEGER NOT NULL DEFAULT 0",
    )

    /**
     * Schema AT v19 — `v18Schema()` plus `18.sqm`'s own `ALTER TABLE user ADD COLUMN deleted`,
     * the state `19.sqm` runs against.
     */
    private fun v19Schema(): List<String> = v18Schema() + listOf(
        "ALTER TABLE user ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0",
    )

    @Test
    fun `the v18 to v19 migration defaults every existing user to not deleted`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v18Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(
            null,
            "INSERT INTO user(id, username, display_name, avatar_url, about) VALUES ('u1', 'alice', 'Alice', NULL, NULL)",
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 18, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertEquals(
            0L,
            db.userQueries.byId("u1").executeAsOne().deleted,
            "every row this device already held predates deletion, by construction (18.sqm's own header)",
        )

        // WRITABLE, through the one statement that writes every column of this row
        // (`User.sq`'s header): the next `upsertUser` this account's tombstone reaches through
        // sets it, exactly as an ordinary profile change already does.
        db.userQueries.upsertUser("u1", "alice", "Alice", null, null, 1L)
        assertEquals(1L, db.userQueries.byId("u1").executeAsOne().deleted)
    }

    @Test
    fun `the v18 to v19 migration also tombstones a row an older build already blanked`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v18Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(
            null,
            "INSERT INTO user(id, username, display_name, avatar_url, about) VALUES ('gone', 'gone', '', NULL, NULL)",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO user(id, username, display_name, avatar_url, about) VALUES ('u1', 'alice', 'Alice', NULL, NULL)",
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 18, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertEquals(
            1L,
            db.userQueries.byId("gone").executeAsOne().deleted,
            "a blank display_name predating this column can only be a tombstone an older build already stored",
        )
        assertEquals(
            0L,
            db.userQueries.byId("u1").executeAsOne().deleted,
            "a named row must not be swept up by the same statement",
        )
    }

    /**
     * The v19 → v20 migration: seven `ADD COLUMN`s across three tables — `attachment`,
     * `sticker_pack`/`sticker`/`sticker_ref` — none of which touches `message` or the FTS
     * index. Real v19 rows in: a queued (unacknowledged) media message with its `attachment`
     * row, exactly the shape "no destructive fallback" protects, plus a seeded sticker
     * pack/sticker and a sent sticker's sidecar.
     */
    @Test
    fun `the v19 to v20 migration preserves every row and adds the animated, borderless and credit columns`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v19Schema().forEach { driver.execute(null, it, 0) }

        driver.execute(null, "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)", 0)
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('queued', NULL, 'conv1', 'me', NULL, NULL, NULL, 'media', NULL, NULL, 975, NULL),
                   ('sent',   'srv-1', 'conv1', 'me', NULL, 4, 6, 'sticker', NULL, 1000, 900, NULL)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"media"}', 'queued', 1, 55, 975)
            """.trimIndent(),
            0,
        )
        // The row "no destructive fallback" exists to protect: a message the user has already
        // been shown as pending, staged and awaiting upload.
        driver.execute(
            null,
            "INSERT INTO attachment(local_id, server_id, kind, mime, size, evicted, local_path) " +
                "VALUES ('queued', NULL, 'image', 'image/gif', 12345, 0, '/outbox/queued')",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO sticker_pack(id, key, title, position) VALUES ('p1', 'moods', 'Moods', 0)",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO sticker(id, pack_id, position, width, height) VALUES ('s1', 'p1', 0, 512, 512)",
            0,
        )
        driver.execute(
            null,
            "INSERT INTO sticker_ref(message_local_id, sticker_id, width, height) VALUES ('sent', 's1', 512, 512)",
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 19, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        val staged = db.attachmentQueries.byLocalId("queued").executeAsOne()
        assertEquals("image/gif", staged.mime, "the staged media survives the header rewrite")
        assertEquals(0L, staged.animated, "a row this device already held is an ordinary still image")
        assertEquals(0L, staged.borderless)
        val outbox = db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne()
        assertEquals(1L, outbox.attempts, "the backoff state survives the upgrade, not just the payload")
        assertEquals(55L, outbox.next_attempt_at)

        val pack = db.stickerQueries.packsInOrder().executeAsList().single()
        assertNull(pack.attribution, "the GD pack needs no credit, exactly as the server's own column is nullable")
        assertNull(pack.license_url)
        val sticker = db.stickerQueries.stickerById("s1").executeAsOne()
        assertNull(sticker.emoji)
        assertEquals(0L, sticker.animated)
        val ref = db.stickerQueries.refByLocalId("sent").executeAsOne()
        assertNull(ref.emoji, "a sticker sent before this migration carries no emoji sidecar value")
        assertEquals(0L, ref.animated)

        db.attachmentQueries.applyUploadResult(
            serverId = "att-1", kind = "image", mime = "image/gif", size = 9999,
            width = 400, height = 400, durationMs = null, blurhash = "abc", filename = null,
            evicted = 0, animated = 1, borderless = 0, localId = "queued",
        )
        assertEquals(1L, db.attachmentQueries.byLocalId("queued").executeAsOne().animated)

        db.stickerQueries.insertPack("p2", "fluent3d", "Fluent 3D", 1, "Microsoft", "https://example.com/mit", "MIT text")
        db.stickerQueries.insertSticker("s2", "p2", 0, 300, 300, "😀", 1L)
        val newSticker = db.stickerQueries.stickerById("s2").executeAsOne()
        assertEquals("😀", newSticker.emoji)
        assertEquals(1L, newSticker.animated)

        // A bare message row for `upsertRefIfCurrent`'s rev gate to compare against.
        driver.execute(
            null,
            "INSERT INTO message(local_id, conversation_id, sender_id, seq, rev, type, local_created_at) " +
                "VALUES ('upserted', 'conv1', 'me', 5, 6, 'sticker', 1200)",
            0,
        )
        db.stickerQueries.upsertRefIfCurrent("upserted", "s2", 300, 300, "😀", 1L, 6)
        val upserted = db.stickerQueries.refByLocalId("upserted").executeAsOne()
        assertEquals("😀", upserted.emoji)
        assertEquals(1L, upserted.animated)
    }

    /**
     * Schema AT v20, the state `20.sqm` runs against, in true physical order: [v16Schema], then
     * `16.sqm`'s request pair, `17.sqm`'s draft pair, `18.sqm`'s tombstone and `19.sqm`'s seven
     * columns. [v18Schema] skips `16.sqm`'s pair, which its own cases never read; this one's
     * case reads `conversation` through `SELECT *`, which maps by position, so the pair has to
     * be where a real v20 device holds it.
     */
    private fun v20Schema(): List<String> = v16Schema() + listOf(
        "ALTER TABLE conversation ADD COLUMN request INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE conversation ADD COLUMN pending INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE conversation ADD COLUMN draft_updated_at INTEGER",
        "ALTER TABLE conversation ADD COLUMN draft_synced INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE user ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE attachment ADD COLUMN animated INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE attachment ADD COLUMN borderless INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE sticker_pack ADD COLUMN attribution TEXT",
        "ALTER TABLE sticker_pack ADD COLUMN license_url TEXT",
        "ALTER TABLE sticker_pack ADD COLUMN license_text TEXT",
        "ALTER TABLE sticker ADD COLUMN emoji TEXT",
        "ALTER TABLE sticker ADD COLUMN animated INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE sticker_ref ADD COLUMN emoji TEXT",
        "ALTER TABLE sticker_ref ADD COLUMN animated INTEGER NOT NULL DEFAULT 0",
    )

    /**
     * The v20 → v21 migration: one `ADD COLUMN` on `conversation`. A real v20 row goes in with
     * a queued message; after the migration the row and the outbox are intact, the flag
     * defaults to 0 (nothing could mark a chat as a flag before), and the column is writable.
     * `MarkedUnreadTest` proves `chatList` reads it.
     */
    @Test
    fun `the v20 to v21 migration defaults the mark-as-unread flag off and keeps every row`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v20Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_seq, local_read_seq, last_message_at) VALUES ('conv1', 'dm', 5, 5, 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'queued', 'conv1', '{"type":"text"}', 'queued', 2, 55, 975)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 20, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        val row = db.conversationQueries.byId("conv1").executeAsOne()
        assertEquals(0L, row.marked_unread, "no row on the device was marked before the column existed")
        assertEquals(5L, row.local_read_seq, "myRead survives the header rewrite")
        assertEquals(2L, db.outboxQueries.byClientIdAndOp("queued", "msg.send").executeAsOne().attempts)

        db.conversationQueries.setMarkedUnread(1, "conv1")
        assertEquals(1L, db.conversationQueries.byId("conv1").executeAsOne().marked_unread, "writable, not merely present")
    }

    /** Schema AT v21: [v20Schema] and `20.sqm`'s one column (its UPDATEs change no shape). */
    private fun v21Schema(): List<String> = v20Schema() + "ALTER TABLE conversation ADD COLUMN marked_unread INTEGER NOT NULL DEFAULT 0"

    /**
     * The v21 → v22 migration: one `ADD COLUMN` on `message`. A real v21 message and its
     * queued send survive, the album id reads null (nothing minted one before), and the column
     * is writable once and then kept.
     */
    @Test
    fun `the v21 to v22 migration adds the album id, null for every row, and keeps them`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v21Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(null, "INSERT INTO conversation(id, type, last_seq, local_read_seq) VALUES ('conv1', 'dm', 5, 5)", 0)
        driver.execute(
            null,
            "INSERT INTO message(local_id, conversation_id, sender_id, type, local_created_at) VALUES ('photo', 'conv1', 'me', 'media', 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO outbox(op, client_id, conversation_id, payload, state, attempts, next_attempt_at, created_at)
            VALUES ('msg.send', 'photo', 'conv1', '{"type":"media"}', 'queued', 1, 55, 975)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 21, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertNull(db.messageQueries.byLocalId("photo").executeAsOne().album_id, "no row had an album id before the column")
        assertEquals(1L, db.outboxQueries.byClientIdAndOp("photo", "msg.send").executeAsOne().attempts)
        db.messageQueries.setAlbumId("a1", "photo")
        db.messageQueries.setAlbumId("a2", "photo")
        assertEquals("a1", db.messageQueries.byLocalId("photo").executeAsOne().album_id, "set once, then kept")
    }

    @Test
    fun `the v20 to v21 migration drops the conversation cursor`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v20Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(null, "INSERT INTO sync_state(key, value) VALUES ('conversations_since', '2026-09-23T10:00:00Z')", 0)
        driver.execute(null, "INSERT INTO sync_state(key, value) VALUES ('user_id', 'me')", 0)

        SkeinDb.Schema.migrate(driver, oldVersion = 20, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertNull(db.syncStateQueries.get("conversations_since").executeAsOneOrNull(), "the next delta is a full pull")
        assertEquals("me", db.syncStateQueries.get("user_id").executeAsOneOrNull(), "and nothing else is dropped")
    }

    @Test
    fun `the v20 to v21 migration seeds myRead from my own participant row`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        v20Schema().forEach { driver.execute(null, it, 0) }
        driver.execute(null, "INSERT INTO sync_state(key, value) VALUES ('user_id', 'me')", 0)
        driver.execute(
            null,
            """
            INSERT INTO conversation(id, type, last_seq, local_read_seq) VALUES
                ('behind', 'dm', 30, 0),
                ('ahead',  'dm', 30, 29),
                ('stub',   'dm', 30, 2)
            """.trimIndent(),
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO participant(conversation_id, user_id, joined_at, last_read_seq) VALUES
                ('behind', 'me',   0, 28),
                ('behind', 'peer', 0, 30),
                ('ahead',  'me',   0, 5)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 20, newVersion = CURRENT).value

        val db = SkeinDb(driver)
        assertEquals(28L, db.conversationQueries.byId("behind").executeAsOne().local_read_seq, "seeded from my row, not the peer's")
        assertEquals(29L, db.conversationQueries.byId("ahead").executeAsOne().local_read_seq, "never moved backwards")
        assertEquals(2L, db.conversationQueries.byId("stub").executeAsOne().local_read_seq, "no self row: unchanged")
    }

    /**
     * The v13 → v14 migration (`migrations/13.sqm`): one ADD COLUMN, one CREATE TABLE, the
     * chain's standing assertions, and both new pieces proved end to end — the conversation's
     * timer column writable, and the expiry sidecar's three write paths (the compose-time
     * stamp's SQL condition, the rev gate, the tombstone subquery).
     */
    @Test
    fun `the v13 to v14 migration preserves every row and adds the timer and its stamps`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val mentionDdl = """
            |CREATE TABLE mention (
            |    message_local_id TEXT NOT NULL,
            |    user_id          TEXT NOT NULL,
            |    PRIMARY KEY (message_local_id, user_id)
            |)
        """.trimMargin()
        val pinDdl = """
            |CREATE TABLE pin (
            |    message_local_id TEXT    NOT NULL PRIMARY KEY,
            |    conversation_id  TEXT    NOT NULL,
            |    pinned_by        TEXT    NOT NULL,
            |    pinned_at        INTEGER
            |)
        """.trimMargin()
        val contactDdl = """
            |CREATE TABLE contact_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    user_id          TEXT NOT NULL,
            |    username         TEXT,
            |    display_name     TEXT,
            |    avatar_url       TEXT
            |)
        """.trimMargin()
        val locationDdl = """
            |CREATE TABLE location_card (
            |    message_local_id TEXT NOT NULL PRIMARY KEY,
            |    lat              REAL NOT NULL,
            |    lng              REAL NOT NULL,
            |    label            TEXT
            |)
        """.trimMargin()
        (V10_SCHEMA + mentionDdl + pinDdl + contactDdl + locationDdl).forEach { driver.execute(null, it, 0) }

        driver.execute(
            null,
            "INSERT INTO conversation(id, type, last_message_at) VALUES ('conv1', 'dm', 1000)",
            0,
        )
        driver.execute(
            null,
            """
            INSERT INTO message(local_id, server_id, conversation_id, sender_id, parent_message_id,
                                seq, rev, type, body, created_at, local_created_at, deleted_at)
            VALUES ('kept', 'srv-1', 'conv1', 'peer', NULL, 3, 5, 'text', 'kept words', 1000, 900, NULL)
            """.trimIndent(),
            0,
        )

        SkeinDb.Schema.migrate(driver, oldVersion = 13, newVersion = CURRENT).value

        val db = SkeinDb(driver)

        // Nothing lost, FTS intact — the standing assertions.
        assertEquals(
            listOf("kept"),
            search(db, "\"kept\"*").map { it.local_id },
            "the message_fts.rowid ↔ message.rowid correspondence must survive the migration",
        )

        // The timer column: writable, readable, and NULL for every migrated row.
        assertEquals(null, db.conversationQueries.byId("conv1").executeAsOne().disappear_seconds)
        db.conversationQueries.setDisappearSeconds(86_400, "conv1")
        assertEquals(86_400L, db.conversationQueries.byId("conv1").executeAsOne().disappear_seconds)

        // The compose-time stamp: a row exactly when the timer is on, at now + timer.
        db.expiryQueries.stampLocal("kept", 10_000, "conv1")
        assertEquals(
            10_000L + 86_400L * 1000L,
            db.messageQueries.messagePage("conv1", 999L, 50L).executeAsList().single().expires_at,
        )
        db.conversationQueries.setDisappearSeconds(null, "conv1")
        db.expiryQueries.stampLocal("kept2-never-inserted", 10_000, "conv1")
        assertEquals(
            1,
            driver.executeQuery(null, "SELECT count(*) FROM expiry", { c ->
                c.next()
                app.cash.sqldelight.db.QueryResult.Value(c.getLong(0)!!.toInt())
            }, 0).value,
            "a timerless conversation stamps nothing",
        )

        // The rev gate, both halves; then the tombstone subquery answers to the server id.
        db.expiryQueries.upsertIfCurrent("kept", 99L, 4)
        assertEquals(
            10_000L + 86_400L * 1000L,
            db.messageQueries.messagePage("conv1", 999L, 50L).executeAsList().single().expires_at,
            "a stale expiry write lands nothing",
        )
        db.expiryQueries.upsertIfCurrent("kept", 99L, 5)
        assertEquals(99L, db.messageQueries.messagePage("conv1", 999L, 50L).executeAsList().single().expires_at)
        db.expiryQueries.deleteForMessage("srv-1")
        assertEquals(null, db.messageQueries.messagePage("conv1", 999L, 50L).executeAsList().single().expires_at)
    }

    /**
     * `localSearch` with every optional filter off — the shape every assertion above wants.
     */
    private fun search(db: SkeinDb, match: String) = db.searchQueries.localSearch(
        match = match,
        cid = null,
        from = null,
        after = null,
        before = null,
        hasLink = 0,
        limit = 50,
    ).executeAsList()

    private companion object {
        /**
         * `conversation` as it stood from v2 through v5 — the v1 columns plus the three group
         * columns `1.sqm` appended, in that physical order, because `ALTER TABLE … ADD COLUMN`
         * appends and this is what those devices actually hold.
         *
         * It is shared by [V2_SCHEMA], [V3_SCHEMA], [V4_SCHEMA] and [V5_SCHEMA] rather than
         * repeated four times, and it is here at all only because `5.sqm` is the first
         * migration since `1.sqm` to touch this table.
         */
        val CONVERSATION_V2 = listOf(
            """
            CREATE TABLE conversation (
                id                      TEXT    NOT NULL PRIMARY KEY,
                type                    TEXT    NOT NULL,
                title                   TEXT,
                avatar_url              TEXT,
                last_seq                INTEGER NOT NULL DEFAULT 0,
                last_rev                INTEGER NOT NULL DEFAULT 0,
                last_message_at         INTEGER,
                last_message_preview    TEXT,
                last_message_sender_id  TEXT,
                last_synced_rev         INTEGER NOT NULL DEFAULT 0,
                local_read_seq          INTEGER NOT NULL DEFAULT 0,
                unread_count            INTEGER NOT NULL DEFAULT 0,
                sort_at                 INTEGER NOT NULL DEFAULT 0,
                draft                   TEXT,
                member_count            INTEGER NOT NULL DEFAULT 0,
                min_read_seq            INTEGER NOT NULL DEFAULT 0,
                min_delivered_seq       INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX conversation_chat_list ON conversation(sort_at DESC)",
            "CREATE INDEX conversation_stale ON conversation(last_synced_rev, last_rev)",
        )

        /**
         * `user` as it stood from v1 through v7 — unchanged for six migrations, because none of
         * them touched it.
         */
        val USER_V1 = listOf(
            """
            CREATE TABLE user (
                id            TEXT NOT NULL PRIMARY KEY,
                username      TEXT NOT NULL,
                display_name  TEXT NOT NULL,
                avatar_url    TEXT
            )
            """.trimIndent(),
            // Two tables every device has held since v1 and no migration has altered, added to
            // the fixture when `20.sqm` became the first migration to read them.
            """
            CREATE TABLE participant (
                conversation_id    TEXT    NOT NULL,
                user_id            TEXT    NOT NULL,
                role               TEXT    NOT NULL DEFAULT 'member',
                joined_at          INTEGER NOT NULL,
                last_read_seq      INTEGER NOT NULL DEFAULT 0,
                last_read_at       INTEGER,
                last_delivered_seq INTEGER NOT NULL DEFAULT 0,
                last_delivered_at  INTEGER,
                muted_until        INTEGER,
                pinned             INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (conversation_id, user_id)
            )
            """.trimIndent(),
            "CREATE TABLE sync_state (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
        )

        /**
         * A frozen copy of the v1 shape — the two tables `migrations/1.sqm` touches, plus
         * [USER_V1] for the reason that constant records. Deliberately duplicated rather than
         * derived from anything current: a migration test whose "before" state tracks the
         * "after" state proves nothing.
         */
        val V1_SCHEMA = USER_V1 + listOf(
            """
            CREATE TABLE outbox (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                op              TEXT    NOT NULL,
                client_id       TEXT    NOT NULL,
                conversation_id TEXT    NOT NULL,
                payload         TEXT    NOT NULL,
                state           TEXT    NOT NULL DEFAULT 'queued',
                attempts        INTEGER NOT NULL DEFAULT 0,
                next_attempt_at INTEGER NOT NULL DEFAULT 0,
                last_error      TEXT,
                created_at      INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE message (
                local_id          TEXT    NOT NULL PRIMARY KEY,
                server_id         TEXT,
                conversation_id   TEXT    NOT NULL,
                sender_id         TEXT    NOT NULL,
                parent_message_id TEXT,
                seq               INTEGER,
                rev               INTEGER,
                type              TEXT    NOT NULL DEFAULT 'text',
                body              TEXT,
                created_at        INTEGER,
                local_created_at  INTEGER NOT NULL,
                edited_at         INTEGER,
                deleted_at        INTEGER
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX message_conv_seq ON message(conversation_id, seq) WHERE seq IS NOT NULL",
            "CREATE UNIQUE INDEX message_server_id ON message(server_id) WHERE server_id IS NOT NULL",
            "CREATE INDEX message_render ON message(conversation_id, COALESCE(seq, 9223372036854775807), local_created_at)",
            """
            CREATE TABLE conversation (
                id                      TEXT    NOT NULL PRIMARY KEY,
                type                    TEXT    NOT NULL,
                title                   TEXT,
                avatar_url              TEXT,
                last_seq                INTEGER NOT NULL DEFAULT 0,
                last_rev                INTEGER NOT NULL DEFAULT 0,
                last_message_at         INTEGER,
                last_message_preview    TEXT,
                last_message_sender_id  TEXT,
                last_synced_rev         INTEGER NOT NULL DEFAULT 0,
                local_read_seq          INTEGER NOT NULL DEFAULT 0,
                unread_count            INTEGER NOT NULL DEFAULT 0,
                sort_at                 INTEGER NOT NULL DEFAULT 0,
                draft                   TEXT
            )
            """.trimIndent(),
        )

        /**
         * A frozen copy of the v2 shape — the two tables `migrations/2.sqm` and its assertions
         * touch. Duplicated for the same reason [V1_SCHEMA] is: a migration test whose
         * "before" state tracks the "after" state proves nothing. `sender_id` is nullable here
         * and `attachment_local_id` is absent, which is exactly what v2 is.
         */
        val V2_SCHEMA = USER_V1 + listOf(
            """
            CREATE TABLE message (
                local_id          TEXT    NOT NULL PRIMARY KEY,
                server_id         TEXT,
                conversation_id   TEXT    NOT NULL,
                sender_id         TEXT,
                parent_message_id TEXT,
                seq               INTEGER,
                rev               INTEGER,
                type              TEXT    NOT NULL DEFAULT 'text',
                body              TEXT,
                created_at        INTEGER,
                local_created_at  INTEGER NOT NULL,
                edited_at         INTEGER,
                deleted_at        INTEGER
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX message_conv_seq ON message(conversation_id, seq) WHERE seq IS NOT NULL",
            "CREATE UNIQUE INDEX message_server_id ON message(server_id) WHERE server_id IS NOT NULL",
            "CREATE INDEX message_render ON message(conversation_id, COALESCE(seq, 9223372036854775807), local_created_at)",
            """
            CREATE TABLE outbox (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                op              TEXT    NOT NULL,
                client_id       TEXT    NOT NULL,
                conversation_id TEXT    NOT NULL,
                payload         TEXT    NOT NULL,
                state           TEXT    NOT NULL DEFAULT 'queued',
                attempts        INTEGER NOT NULL DEFAULT 0,
                next_attempt_at INTEGER NOT NULL DEFAULT 0,
                last_error      TEXT,
                created_at      INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX outbox_client_op ON outbox(client_id, op)",
            "CREATE INDEX outbox_due ON outbox(state, next_attempt_at, id)",
        ) + CONVERSATION_V2

        /**
         * A frozen copy of the v3 shape — the three tables `migrations/3.sqm` and its
         * assertions touch. Duplicated for the same reason [V1_SCHEMA] and [V2_SCHEMA] are.
         * `attachment_local_id` is present and last (that is what `2.sqm`'s `ALTER TABLE … ADD
         * COLUMN` leaves behind), `attachment` exists, and there is no `reaction` table and no
         * `message_parent` index — which is exactly what v3 is.
         */
        val V3_SCHEMA = USER_V1 + listOf(
            """
            CREATE TABLE message (
                local_id          TEXT    NOT NULL PRIMARY KEY,
                server_id         TEXT,
                conversation_id   TEXT    NOT NULL,
                sender_id         TEXT,
                parent_message_id TEXT,
                seq               INTEGER,
                rev               INTEGER,
                type              TEXT    NOT NULL DEFAULT 'text',
                body              TEXT,
                created_at        INTEGER,
                local_created_at  INTEGER NOT NULL,
                edited_at         INTEGER,
                deleted_at        INTEGER,
                attachment_local_id TEXT
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX message_conv_seq ON message(conversation_id, seq) WHERE seq IS NOT NULL",
            "CREATE UNIQUE INDEX message_server_id ON message(server_id) WHERE server_id IS NOT NULL",
            "CREATE INDEX message_render ON message(conversation_id, COALESCE(seq, 9223372036854775807), local_created_at)",
            """
            CREATE TABLE attachment (
                local_id    TEXT    NOT NULL PRIMARY KEY,
                server_id   TEXT,
                kind        TEXT    NOT NULL,
                mime        TEXT    NOT NULL,
                size        INTEGER NOT NULL,
                width       INTEGER,
                height      INTEGER,
                duration_ms INTEGER,
                blurhash    TEXT,
                evicted     INTEGER NOT NULL DEFAULT 0,
                local_path  TEXT,
                thumb_path  TEXT
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX attachment_server_id ON attachment(server_id) WHERE server_id IS NOT NULL",
            """
            CREATE TABLE outbox (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                op              TEXT    NOT NULL,
                client_id       TEXT    NOT NULL,
                conversation_id TEXT    NOT NULL,
                payload         TEXT    NOT NULL,
                state           TEXT    NOT NULL DEFAULT 'queued',
                attempts        INTEGER NOT NULL DEFAULT 0,
                next_attempt_at INTEGER NOT NULL DEFAULT 0,
                last_error      TEXT,
                created_at      INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE UNIQUE INDEX outbox_client_op ON outbox(client_id, op)",
            "CREATE INDEX outbox_due ON outbox(state, next_attempt_at, id)",
        ) + CONVERSATION_V2

        /**
         * A frozen copy of the v4 shape — everything `migrations/4.sqm` and its assertions
         * touch. Duplicated for the same reason [V1_SCHEMA], [V2_SCHEMA] and [V3_SCHEMA] are.
         * `reaction` and `message_parent` are present (that is what `3.sqm` adds) and there is
         * no `message_fts` and no trigger — which is exactly what v4 is.
         */
        val V4_SCHEMA = V3_SCHEMA + listOf(
            """
            CREATE TABLE reaction (
                message_local_id TEXT NOT NULL,
                user_id          TEXT NOT NULL,
                emoji            TEXT NOT NULL,
                PRIMARY KEY (message_local_id, user_id)
            )
            """.trimIndent(),
            "CREATE INDEX message_parent ON message(conversation_id, parent_message_id) " +
                "WHERE parent_message_id IS NOT NULL",
        )

        /**
         * A frozen copy of the v5 shape — everything `migrations/5.sqm` and its assertions
         * touch. Duplicated for the same reason [V1_SCHEMA] … [V4_SCHEMA] are.
         *
         * `message_fts` and its three triggers are what it adds beyond [V4_SCHEMA], and they
         * are the whole point of the v5 → v6 case: the migration has to run over a live
         * external-content index. Rows inserted after these statements are indexed by
         * `message_fts_ai` exactly as a v5 device's are, which is why the fixture writes its
         * messages afterwards rather than bulk-loading the index.
         */
        val V5_SCHEMA = V4_SCHEMA + listOf(
            """
            CREATE VIRTUAL TABLE message_fts USING fts5(
                body,
                content = 'message',
                content_rowid = 'rowid'
            )
            """.trimIndent(),
            """
            CREATE TRIGGER message_fts_ai AFTER INSERT ON message
            WHEN new.body IS NOT NULL AND new.deleted_at IS NULL
            BEGIN
                INSERT INTO message_fts(rowid, body) VALUES (new.rowid, new.body);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER message_fts_ad AFTER DELETE ON message
            WHEN old.body IS NOT NULL
            BEGIN
                INSERT INTO message_fts(message_fts, rowid, body) VALUES ('delete', old.rowid, old.body);
            END
            """.trimIndent(),
            """
            CREATE TRIGGER message_fts_au AFTER UPDATE OF body, deleted_at ON message
            BEGIN
                INSERT INTO message_fts(message_fts, rowid, body)
                SELECT 'delete', old.rowid, old.body WHERE old.body IS NOT NULL;
                INSERT INTO message_fts(rowid, body)
                SELECT new.rowid, new.body WHERE new.body IS NOT NULL AND new.deleted_at IS NULL;
            END
            """.trimIndent(),
        )

        val V6_SCHEMA = V5_SCHEMA + listOf(
            """
            CREATE TABLE folder (
                id       TEXT    NOT NULL PRIMARY KEY,
                name     TEXT    NOT NULL,
                position INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "ALTER TABLE conversation ADD COLUMN folder_id   TEXT",
            "ALTER TABLE conversation ADD COLUMN archived_at INTEGER",
            "ALTER TABLE message      ADD COLUMN scheduled_at INTEGER",
        )

        val V7_SCHEMA = V6_SCHEMA + listOf(
            """
            CREATE TABLE link_preview (
                local_id    TEXT NOT NULL PRIMARY KEY,
                url         TEXT NOT NULL,
                title       TEXT,
                description TEXT,
                image_url   TEXT
            )
            """.trimIndent(),
        )

        val V8_SCHEMA = V7_SCHEMA + listOf(
            "ALTER TABLE attachment ADD COLUMN filename TEXT",
            "ALTER TABLE user       ADD COLUMN about    TEXT",
            """
            CREATE TABLE starred (
                local_id   TEXT    NOT NULL PRIMARY KEY,
                starred_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE block (
                user_id    TEXT    NOT NULL PRIMARY KEY,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )

        /**
         * v9 is v8 plus `8.sqm`'s single `ALTER`, in that statement's own position — `ADD
         * COLUMN` appends, and that order is what a real v9 device holds.
         *
         * It carries no `poll` or `poll_vote`, which is exactly what v9 is.
         */
        val V9_SCHEMA = V8_SCHEMA + listOf(
            "ALTER TABLE conversation ADD COLUMN wallpaper TEXT",
        )

        /** v10 is v9 plus `9.sqm`'s two tables. It carries no `mention`, which is what v10 is. */
        val V10_SCHEMA = V9_SCHEMA + listOf(
            """
            CREATE TABLE poll (
                message_local_id TEXT    NOT NULL,
                option_idx       INTEGER NOT NULL,
                label            TEXT    NOT NULL,
                multi            INTEGER NOT NULL DEFAULT 0,
                closed           INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (message_local_id, option_idx)
            )
            """.trimIndent(),
            """
            CREATE TABLE poll_vote (
                message_local_id TEXT    NOT NULL,
                user_id          TEXT    NOT NULL,
                option_idx       INTEGER NOT NULL,
                PRIMARY KEY (message_local_id, user_id, option_idx)
            )
            """.trimIndent(),
        )
    }
}
