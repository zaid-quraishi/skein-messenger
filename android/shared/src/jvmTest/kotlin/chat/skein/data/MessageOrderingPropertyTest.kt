package chat.skein.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.db.SkeinDb
import chat.skein.db.applySkeinPragmas
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.map
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageOrderingPropertyTest {

    private fun freshDb(): SkeinDb {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        SkeinDb.Schema.create(driver)
        driver.applySkeinPragmas()
        return SkeinDb(driver)
    }

    @Test
    fun `pending sorts after max seq by compose time, and acked order is stable under any interleaving`() = runTest {
        checkAll(
            ITERATIONS,
            Arb.list(Arb.long(0L..10_000_000L), 0..15).map { it.distinct() },
            Arb.list(Arb.long(0L..10_000_000L), 0..15).map { it.distinct() },
        ) { ackedTimes, pendingTimes ->
            val db = freshDb()
            db.conversationQueries.insertStubIfAbsent("c", "dm")

            // seq = arrival rank, deliberately unrelated to compose time, and inserted in a
            // SHUFFLED order: a real sync batch commits `rev`-ordered rows whose `seq` order
            // can differ completely from receipt order.
            val acked = ackedTimes.mapIndexed { i, t -> Triple("acked-$i", (i + 1).toLong(), t) }
            acked.shuffled().forEach { (id, seq, t) ->
                db.messageQueries.upsertFromServer(
                    localId = id, serverId = "srv-$id", cid = "c", senderId = "peer", parentId = null,
                    seq = seq, rev = seq, type = "text", body = "x", createdAt = t,
                    localCreatedAt = t, editedAt = null, deletedAt = null,
                )
            }

            val ackedOrderBeforePending = db.messageQueries.messagePage("c", Long.MAX_VALUE, PAGE).executeAsList().map { it.local_id }

            // insertPending clamps to MAX(:now, MAX(existing local_created_at)+1) so a
            // backwards-rolled clock cannot reorder a user's own pending messages — meaning the
            // stored local_created_at can differ from the raw generated `t` once more than one
            // pending row shares a conversation. The property under test is about the stored
            // value, so track that, not `t`.
            val pending = pendingTimes.mapIndexed { i, t -> "pending-$i" to t }
            val storedLocalCreatedAt = mutableMapOf<String, Long>()
            pending.shuffled().forEach { (id, t) ->
                db.messageQueries.insertPending(id, "c", "me", null, "hi", t)
                storedLocalCreatedAt[id] = db.messageQueries.byLocalId(id).executeAsOne().local_created_at
            }

            val after = db.messageQueries.messagePage("c", Long.MAX_VALUE, PAGE).executeAsList()

            // Property 1 — an already-displayed acked message never moves: its position
            // relative to every OTHER acked message survives inserting any number of pending
            // rows, in any order, at any compose time.
            assertEquals(
                ackedOrderBeforePending,
                after.filter { it.seq != null }.map { it.local_id },
                "inserting pending rows must not reorder the already-acked rows among themselves",
            )

            // Property 2 — every pending row outranks every acked row, unconditionally:
            // COALESCE(seq, MAX_LONG) never lets a real seq beat a NULL one.
            if (pending.isNotEmpty() && acked.isNotEmpty()) {
                val lastPendingIndex = after.indexOfLast { it.seq == null }
                val firstAckedIndex = after.indexOfFirst { it.seq != null }
                assertTrue(lastPendingIndex < firstAckedIndex, "every pending row must sort ahead of every acked row")
            }

            // Property 3 — among pending rows, ordering is purely by local compose time,
            // newest first (the order reverseLayout renders at the visual bottom).
            val pendingIdsInOrder = after.filter { it.seq == null }.map { it.local_id }
            val expectedPendingOrder = pending.map { it.first }.sortedByDescending { storedLocalCreatedAt.getValue(it) }
            assertEquals(expectedPendingOrder, pendingIdsInOrder, "pending-among-pending must sort by (stored) local compose time")
        }
    }

    private companion object {
        const val ITERATIONS = 200
        const val PAGE = 1_000L
    }
}
