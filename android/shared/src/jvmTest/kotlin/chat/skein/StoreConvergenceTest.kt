package chat.skein

import chat.skein.data.LocalMessage
import chat.skein.db.SkeinDb
import chat.skein.platform.JvmPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The properties the whole offline story rests on, exercised headlessly on the JVM with an
 * in-memory SQLite — no emulator, ~2 seconds.
 */
class StoreConvergenceTest {

    private fun db(): SkeinDb = SkeinDb(JvmPlatform().sqlDriver())

    private fun upsert(db: SkeinDb, m: LocalMessage) {
        db.conversationQueries.insertStubIfAbsent(m.conversationId, "dm")
        db.messageQueries.upsertFromServer(
            localId = m.localId,
            serverId = m.serverId,
            cid = m.conversationId,
            senderId = m.senderId,
            parentId = m.parentId,
            seq = m.seq,
            rev = m.rev,
            type = m.type,
            body = m.body,
            createdAt = m.createdAt,
            localCreatedAt = m.createdAt ?: 1L,
            editedAt = m.editedAt,
            deletedAt = m.deletedAt,
        )
    }

    private fun serverRow(clientId: String, seq: Long, rev: Long) = LocalMessage(
        localId = clientId,
        serverId = "srv-$seq",
        conversationId = "conv1",
        senderId = "me",
        parentId = null,
        seq = seq,
        rev = rev,
        type = "text",
        body = "hello",
        createdAt = 1_000,
        editedAt = null,
        deletedAt = null,
    )

    @Test
    fun `a sync batch lands on the pending row rather than creating a second one`() {
        val db = db()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")
        db.messageQueries.insertPending("cid-1", "conv1", "me", null, "hello", 500)

        val pending = db.messageQueries.byLocalId("cid-1").executeAsOne()
        assertNull(pending.seq, "seq IS NULL is the definition of pending")

        upsert(db, serverRow("cid-1", seq = 7, rev = 9))

        val rows = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(1, rows.size, "no duplicate bubble")
        assertEquals(7L, rows.single().seq)
        assertEquals("srv-7", rows.single().server_id)
        assertEquals(500L, rows.single().local_created_at, "local_created_at must not move under the user's scroll")
    }

    @Test
    fun `upsertFromServer is idempotent`() {
        val db = db()
        upsert(db, serverRow("cid-2", seq = 3, rev = 4))
        val first = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        upsert(db, serverRow("cid-2", seq = 3, rev = 4))
        upsert(db, serverRow("cid-2", seq = 3, rev = 4))
        val second = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList()
        assertEquals(first, second)
        assertEquals(1, second.size)
    }

    @Test
    fun `pending messages sort after the highest known seq`() {
        val db = db()
        upsert(db, serverRow("acked-a", seq = 1, rev = 1))
        upsert(db, serverRow("acked-b", seq = 2, rev = 2))
        db.messageQueries.insertPending("pending-1", "conv1", "me", null, "later", 10)
        db.messageQueries.insertPending("pending-2", "conv1", "me", null, "latest", 5)

        val ids = db.messageQueries.messagePage("conv1", Long.MAX_VALUE, 50).executeAsList().map { it.local_id }
        // reverseLayout renders index 0 at the visual bottom, so the pending pair leads.
        assertEquals(listOf("pending-2", "pending-1", "acked-b", "acked-a"), ids)
    }

    @Test
    fun `pending order survives a backwards clock`() {
        val db = db()
        db.messageQueries.insertPending("p1", "conv1", "me", null, "first", 1_000)
        db.messageQueries.insertPending("p2", "conv1", "me", null, "second", 10) // clock rolled back
        val first = db.messageQueries.byLocalId("p1").executeAsOne().local_created_at
        val second = db.messageQueries.byLocalId("p2").executeAsOne().local_created_at
        assertTrue(second > first, "the later compose must still sort later")
    }

    @Test
    fun `dueHeads skips a failed row and serves the next one`() {
        val db = db()
        db.outboxQueries.enqueue("msg.send", "a", "conv1", "{}", 0, 0)
        db.outboxQueries.enqueue("msg.send", "b", "conv1", "{}", 0, 0)
        val firstId = db.outboxQueries.byClientIdAndOp("a", "msg.send").executeAsOne().id

        assertEquals(listOf("a"), db.outboxQueries.dueHeads(1).executeAsList().map { it.client_id })
        db.outboxQueries.markFailed("validation_failed", firstId)
        assertEquals(listOf("b"), db.outboxQueries.dueHeads(1).executeAsList().map { it.client_id })
    }

    @Test
    fun `expiry is measured from compose time not from process start`() {
        val db = db()
        val dayMs = 24L * 60 * 60 * 1000
        db.outboxQueries.enqueue("msg.send", "old", "conv1", "{}", 0, 0)
        db.outboxQueries.enqueue("msg.send", "new", "conv1", "{}", 0, dayMs)
        db.outboxQueries.expireOlderThan(dayMs)
        assertEquals("failed", db.outboxQueries.byClientIdAndOp("old", "msg.send").executeAsOne().state)
        assertEquals("queued", db.outboxQueries.byClientIdAndOp("new", "msg.send").executeAsOne().state)
    }

    @Test
    fun `setSyncedRev is monotonic and clampSyncedRev is the only way down`() {
        val db = db()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")
        db.conversationQueries.setSyncedRev(10, "conv1")
        db.conversationQueries.setSyncedRev(5, "conv1")
        assertEquals(10L, db.conversationQueries.byId("conv1").executeAsOne().last_synced_rev)
        db.conversationQueries.clampSyncedRev(5, "conv1")
        assertEquals(5L, db.conversationQueries.byId("conv1").executeAsOne().last_synced_rev)
    }

    @Test
    fun `unread is arithmetic not a row count`() {
        val db = db()
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")
        db.conversationQueries.applyNew(10, "hi", "peer", 1, 10, "conv1")
        db.conversationQueries.setLocalReadSeq(4, "conv1")
        assertEquals(6L, db.conversationQueries.chatList("me", 0, null, 0, 0, 10).executeAsOne().unread)
    }

    @Test
    fun `the chat list is pinned-first and totally ordered`() {
        val db = db()
        listOf("c1", "c2", "c3").forEach { db.conversationQueries.insertStubIfAbsent(it, "dm") }
        db.conversationQueries.applyNew(1, "x", "p", 100, 1, "c1")
        db.conversationQueries.applyNew(1, "x", "p", 300, 1, "c2")
        db.conversationQueries.applyNew(1, "x", "p", 300, 1, "c3")
        db.participantQueries.upsertParticipant("c1", "me", "member", 0, 0, null, 0, null)
        db.participantQueries.upsertParticipant("c2", "me", "member", 0, 0, null, 0, null)
        db.participantQueries.upsertParticipant("c3", "me", "member", 0, 0, null, 0, null)
        db.participantQueries.setPinned(1, "c1", "me")

        assertEquals(
            listOf("c1", "c2", "c3"),
            db.conversationQueries.chatList("me", 0, null, 0, 0, 10).executeAsList().map { it.id },
        )
    }

    @Test
    fun `the sqlite in use supports upsert`() {
        val db = db()
        db.userQueries.upsertUser("u1", "alice", "Alice", null, null, 0L)
        db.userQueries.upsertUser("u1", "alice2", "Alice Two", null, null, 0L)
        val user = db.userQueries.byId("u1").executeAsOne()
        assertEquals("alice2", user.username)
        assertNotNull(user.display_name)
    }
}
