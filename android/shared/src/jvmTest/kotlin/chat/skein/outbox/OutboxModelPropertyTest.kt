package chat.skein.outbox

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.data.replaceAll
import chat.skein.db.SkeinDb
import chat.skein.db.applySkeinPragmas
import chat.skein.net.OpType
import chat.skein.net.ReactPayload
import chat.skein.net.SkeinJson
import chat.skein.net.WireReaction
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CONVERSATION_ID = "conv"
private const val ME = "me"

/** Mimics the one property the real server guarantees: dedup by `client_id`. */
private class SimulatedServer {
    data class Stored(val messageId: String, val seq: Long, val rev: Long)

    private val byClientId = mutableMapOf<String, Stored>()
    private var nextSeq = 1L

    /** `client_id` → the emoji this device's user holds on that message, absent for none. */
    private val reactions = mutableMapOf<String, String>()

    /**
     * A repeat `client_id` is idempotent: it returns the ALREADY-stored row, never a new one.
     */
    fun accept(clientId: String): Stored = byClientId.getOrPut(clientId) {
        Stored(messageId = "srv-$clientId", seq = nextSeq, rev = nextSeq).also { nextSeq += 1 }
    }

    fun countFor(clientId: String): Int = if (clientId in byClientId) 1 else 0

    fun seqFor(clientId: String): Long? = byClientId[clientId]?.seq

    /**
     * A react allocates a fresh `rev` on the message and changes nothing else — no `seq`, no
     * body, no timestamps.
     *
     * @return the message's new `rev` and its COMPLETE reaction list — the two keys the real
     *  route answers with, and what the client replaces its local rows from.
     */
    fun react(clientId: String, emoji: String?): Pair<Long, List<WireReaction>> {
        if (emoji == null) reactions.remove(clientId) else reactions[clientId] = emoji
        return nextSeq++ to reactions[clientId]?.let { listOf(WireReaction(ME, it)) }.orEmpty()
    }

    fun holds(clientId: String): String? = reactions[clientId]
}

/**
 * Drives the real [OutboxReducer] — the actual production state machine, not a reimplementation
 * of it — against a durable in-memory [SkeinDb] and a [SimulatedServer], synchronously, with no
 * coroutines and no real network. That is what makes thousands of random command sequences fast
 * and deterministic:
 *
 * - `db` and `server` are the two things that must survive a [kill] — one is on disk on a real
 *   device, the other is a different process entirely.
 * - `state` (the reducer's in-memory bookkeeping — in-flight rows, per-conversation heads,
 *   abort/backoff flags) is exactly what [kill] discards and a fresh [OutboxState] replaces.
 */
private class OutboxModel {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
        SkeinDb.Schema.create(it)
        it.applySkeinPragmas()
    }

    val db: SkeinDb = SkeinDb(driver)
    val server = SimulatedServer()
    val allClientIds: MutableList<String> = mutableListOf()

    /** One entry per react ENQUEUED, so a repeat both alternates the emoji and is visible. */
    val reacted: MutableList<String> = mutableListOf()

    private val reducer = OutboxReducer()
    private var state = OutboxState()
    private var nowTick = 1L

    init {
        db.conversationQueries.insertStubIfAbsent(CONVERSATION_ID, "dm")
    }

    fun send() {
        val clientId = "c${allClientIds.size}"
        allClientIds += clientId
        db.messageQueries.insertPending(clientId, CONVERSATION_ID, ME, null, "hi", nowTick)
        db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, CONVERSATION_ID, "{}", 0L, nowTick)
        nowTick += 1
        pump()
    }

    fun react() {
        val clientId = allClientIds.lastOrNull { db.messageQueries.byLocalId(it).executeAsOneOrNull()?.seq != null } ?: return
        reacted += clientId
        // Alternates set/clear so both routes, and the payload that means each, are exercised.
        val emoji = if (reacted.count { it == clientId } % 2 == 0) null else "👍"
        db.outboxQueries.enqueueOrReplace(OpType.MSG_REACT, clientId, CONVERSATION_ID, payload(emoji), 0L, nowTick)
        nowTick += 1
        pump()
    }

    /** Resolves whatever is currently in flight (if anything) as a server success. */
    fun ack() {
        val row = inFlightRow() ?: return
        val ack = if (row.op == OpType.MSG_REACT) {
            val (rev, reactions) = server.react(row.clientId, emojiOf(row.payload))
            AckSummary(row.clientId, "srv-${row.clientId}", rev = rev, reactions = reactions)
        } else {
            val stored = server.accept(row.clientId)
            AckSummary(row.clientId, stored.messageId, stored.seq, stored.rev, createdAt = null)
        }
        reduceAndApply(OutboxEvent.AttemptSucceeded(row, ack))
        pump()
    }

    /**
     * Resolves whatever is currently in flight as a TRANSIENT failure — but the simulated
     * server still accepts the message first.
     */
    fun nack() {
        val row = inFlightRow() ?: return
        if (row.op == OpType.MSG_REACT) server.react(row.clientId, emojiOf(row.payload)) else server.accept(row.clientId)
        reduceAndApply(OutboxEvent.AttemptFailed(row, "network", nowTick))
        pump()
    }

    /** In-memory bookkeeping does not survive a process death; the DB and the server do. */
    fun kill() {
        state = OutboxState()
    }

    /**
     * A fresh process is exactly what `OutboxEvent.ProcessStarted` models (`OutboxWorker`).
     */
    fun restart() {
        reduceAndApply(OutboxEvent.ProcessStarted)
        pump()
    }

    /** An immediate-retry trigger: clears backoff, never `attempts`. */
    fun reconnect() {
        reduceAndApply(OutboxEvent.NetworkValidated)
        pump()
    }

    /**
     * The send is tried first because a react can only exist for a message whose send has
     * already been acked and deleted — so at most one of the two ever answers, and which one
     * it is says which op is in flight.
     */
    private fun inFlightRow(): OutboxRow? {
        val clientId = state.heads[CONVERSATION_ID] ?: return null
        val send = db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_SEND).executeAsOneOrNull()
        return (send ?: db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_REACT).executeAsOneOrNull())?.toRow()
    }

    /**
     * Loads whatever is due and lets the reducer decide the next attempt, exactly like
     * `Sender.drainOnce`'s inner loop — but resolving that attempt is a separate, explicit
     * action ([ack] / [nack]), never done here.
     */
    private fun pump() {
        val rows = db.outboxQueries.dueHeads(nowTick).executeAsList().map { it.toRow() }
        reduceAndApply(OutboxEvent.DueRowsLoaded(rows, nowTick))
    }

    private fun reduceAndApply(event: OutboxEvent) {
        val (newState, effects) = reducer.reduce(state, event)
        state = newState
        effects.forEach { effect ->
            when (effect) {
                is OutboxEffect.ApplyAck -> applyAckToDbByOp(effect.row, effect.ack)
                is OutboxEffect.Reschedule -> db.outboxQueries.reschedule(effect.attempts.toLong(), effect.at, effect.reason, effect.id)
                is OutboxEffect.MarkFailed -> db.outboxQueries.markFailed(effect.reason, effect.id)
                OutboxEffect.ClearBackoff -> db.outboxQueries.clearBackoff()
                else -> Unit // Attempt/EnsureScheduled/CancelScheduled/LoadDueRows/AbortPass/ClearSession/Requeue: not modelled
            }
        }
    }

    /** Mirrors `Sender.applyAck`'s branch on `row.op`. */
    private fun applyAckToDbByOp(row: OutboxRow, ack: AckSummary) {
        if (row.op == OpType.MSG_REACT) applyReactToDb(row, ack) else applyAckToDb(row, ack)
    }

    /** `bumpRev` FIRST so the rev-gated `replaceAll` reads a settled value, then the CAS. */
    private fun applyReactToDb(row: OutboxRow, ack: AckSummary) {
        db.messageQueries.bumpRev(ack.rev, row.clientId)
        db.reactionQueries.replaceAll(row.clientId, ack.reactions.orEmpty(), ack.rev)
        db.outboxQueries.deleteIfUnchanged(row.id, row.payload)
    }

    /**
     * Mirrors `Sender.applyAck`'s msg.send branch exactly: the DB guard that stops a late ack
     * from resurrecting a message the user already deleted.
     */
    private fun applyAckToDb(row: OutboxRow, ack: AckSummary) {
        val existing = db.messageQueries.byLocalId(row.clientId).executeAsOneOrNull()
        if (existing != null) {
            db.messageQueries.upsertFromServer(
                localId = row.clientId, serverId = ack.messageId, cid = existing.conversation_id,
                senderId = existing.sender_id, parentId = existing.parent_message_id,
                seq = ack.seq, rev = ack.rev, type = existing.type, body = existing.body,
                createdAt = ack.createdAt ?: existing.created_at, localCreatedAt = existing.local_created_at,
                editedAt = existing.edited_at, deletedAt = existing.deleted_at,
            )
        }
        db.outboxQueries.deleteById(row.id)
    }
}

private enum class Action { SEND, REACT, ACK, NACK, KILL, RESTART, RECONNECT }

/**
 * What `MessageRepository.react` writes: `{"emoji":"…"}`, or `{}` where absent means clear.
 */
private fun payload(emoji: String?): String = SkeinJson.encodeToString(ReactPayload.serializer(), ReactPayload(emoji))

private fun emojiOf(payload: String): String? = SkeinJson.decodeFromString(ReactPayload.serializer(), payload).emoji

class OutboxModelPropertyTest {

    @Test
    fun `no client_id ever exists twice on the server, and a locally-sent message always matches it exactly`() = runTest {
        checkAll(ITERATIONS, Arb.list(Arb.enum<Action>(), 1..40)) { actions ->
            val model = OutboxModel()

            actions.forEach { action ->
                when (action) {
                    Action.SEND -> model.send()
                    Action.REACT -> model.react()
                    Action.ACK -> model.ack()
                    Action.NACK -> model.nack()
                    Action.KILL -> model.kill()
                    Action.RESTART -> model.restart()
                    Action.RECONNECT -> model.reconnect()
                }
            }

            model.allClientIds.forEach { clientId ->
                val serverCount = model.server.countFor(clientId)
                assertTrue(serverCount <= 1, "server holds $serverCount rows for client_id=$clientId, sequence=$actions")

                val local = model.db.messageQueries.byLocalId(clientId).executeAsOneOrNull()
                val locallySent = local?.seq != null
                if (locallySent) {
                    assertEquals(
                        1,
                        serverCount,
                        "client_id=$clientId shows sent locally but the server has $serverCount rows for it, sequence=$actions",
                    )
                    assertEquals(
                        model.server.seqFor(clientId),
                        local.seq,
                        "client_id=$clientId's seq was rewritten by a react ack, sequence=$actions",
                    )
                }
            }
        }
    }

    @Test
    fun `a drained react leaves the device holding exactly what the server holds`() = runTest {
        checkAll(ITERATIONS, Arb.list(Arb.enum<Action>(), 1..40)) { actions ->
            val model = OutboxModel()

            actions.forEach { action ->
                when (action) {
                    Action.SEND -> model.send()
                    Action.REACT -> model.react()
                    Action.ACK -> model.ack()
                    Action.NACK -> model.nack()
                    Action.KILL -> model.kill()
                    Action.RESTART -> model.restart()
                    Action.RECONNECT -> model.reconnect()
                }
            }

            model.allClientIds.forEach { clientId ->
                val queued = model.db.outboxQueries.byClientIdAndOp(clientId, OpType.MSG_REACT).executeAsOneOrNull()
                if (queued == null && clientId in model.reacted) {
                    assertEquals(
                        model.server.holds(clientId),
                        model.db.reactionQueries.forMessage(clientId).executeAsOneOrNull()?.emoji,
                        "client_id=$clientId drained its react but device and server disagree, sequence=$actions",
                    )
                }
            }
        }
    }

    private companion object {
        const val ITERATIONS = 300
    }
}
