package chat.skein.outbox

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.data.TransactionRunner
import chat.skein.db.Outbox
import chat.skein.db.SkeinDb
import chat.skein.platform.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

/**
 * What one run of the 24-hour expiry sweep abandoned, and the only two facts any caller needs
 * about it.
 *
 * @property abandonedReacts the `client_id` of every `msg.react` row parked, whose optimistic
 *  chip no sync will ever correct — the react never reached the server, so the message
 *  allocated no new `rev` and appears in no later batch.
 * @property parkedOps the distinct `op` values among the rows parked. `Sender` reads it to
 *  answer one question — did a `conv.*` op expire — because those two ops leave an optimistic
 *  value behind that no delta is coming to correct either. See `Sender.expireStale`.
 */
data class ExpirySweep(val abandonedReacts: List<String>, val parkedOps: Set<String>)

/** The durable queue. There is no in-memory queue — the outbox *is* the `outbox` table. */
class OutboxRepository(private val db: SkeinDb, private val write: TransactionRunner, private val clock: Clock) {
    suspend fun dueHeads(now: Long = clock.nowMillis()): List<OutboxRow> = write.write {
        db.outboxQueries.dueHeads(now).executeAsList().map { it.toRow() }
    }

    suspend fun hasQueued(): Boolean = write.write { db.outboxQueries.hasQueued().executeAsOne() }

    suspend fun queuedCount(): Long = write.write { db.outboxQueries.queuedCount().executeAsOne() }

    /** Resets `next_attempt_at`, not `attempts`. */
    suspend fun clearBackoff() = write.write { db.outboxQueries.clearBackoff() }

    suspend fun markFailed(id: Long, reason: String) = write.write { db.outboxQueries.markFailed(reason, id) }

    suspend fun failSendFor(clientId: String, reason: String) = write.write {
        db.outboxQueries.failSendFor(reason, clientId)
    }

    suspend fun reschedule(id: Long, attempts: Int, at: Long, reason: String?) = write.write {
        db.outboxQueries.reschedule(attempts.toLong(), at, reason, id)
    }

    suspend fun delete(id: Long) = write.write { db.outboxQueries.deleteById(id) }

    /**
     * Manual retry: `state='queued'`, `next_attempt_at=0`, `attempts=0`, `last_error=NULL`,
     * the 24-hour window restarted from the moment of the retry — and the original `client_id`
     * reused, never a new one, even for a message the server had in fact stored.
     */
    suspend fun requeueFailed(clientId: String) = write.write {
        db.outboxQueries.requeueFailed(clock.nowMillis(), clientId)
    }

    /** The 24-hour expiry sweep. */
    suspend fun expireStale(now: Long = clock.nowMillis()): ExpirySweep = write.write {
        val cutoff = now - EXPIRY_MILLIS
        val abandonedReacts = db.outboxQueries.expiringReacts(cutoff).executeAsList()
        val alreadyParked = db.outboxQueries.allFailed().executeAsList().mapTo(HashSet()) { it.id }
        db.outboxQueries.expireOlderThan(cutoff)
        val parkedOps = db.outboxQueries.allFailed().executeAsList()
            .filterNot { it.id in alreadyParked }
            .mapTo(HashSet()) { it.op }
        ExpirySweep(abandonedReacts, parkedOps)
    }

    suspend fun byClientId(clientId: String, op: String): Outbox? = write.write {
        db.outboxQueries.byClientIdAndOp(clientId, op).executeAsOneOrNull()
    }

    suspend fun enqueue(op: String, clientId: String, conversationId: String, payload: String) = write.write {
        db.outboxQueries.enqueue(op, clientId, conversationId, payload, 0L, clock.nowMillis())
    }

    fun failedFlow(): Flow<List<Outbox>> = db.outboxQueries.allFailed().asFlow().mapToList(Dispatchers.IO)

    private companion object {
        const val EXPIRY_MILLIS = 24L * 60 * 60 * 1000
    }
}

internal fun Outbox.toRow(): OutboxRow = OutboxRow(
    id = id,
    op = op,
    clientId = client_id,
    conversationId = conversation_id,
    payload = payload,
    attempts = attempts.toInt(),
    createdAt = created_at,
)
