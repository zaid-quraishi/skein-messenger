package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOne
import chat.skein.db.AllBlocks
import chat.skein.db.SkeinDb
import chat.skein.net.SkeinApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class BlockRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    /**
     * `true` while a decoy session is open — the producer pattern `ConversationRepository`
     * takes. Defaulted so every existing construction is unchanged.
     */
    private val decoy: Flow<Boolean> = flowOf(false),
) {

    /**
     * Settings > Privacy: the whole list with the names and avatars to render it, from one
     * query, offline. Re-emits when a display name or avatar arrives on a later delta, because
     * `allBlocks`' `LEFT JOIN user` registers this Flow against `user` too.
     *
     * Empty under decoy: the table is local, so the HTTP guard never sees it, and a fresh
     * install has blocked nobody.
     */
    fun allFlow(): Flow<List<AllBlocks>> = db.blockQueries.allBlocks().asFlow().mapToList(Dispatchers.IO).combine(decoy) { rows, isDecoy ->
        if (isDecoy) emptyList() else rows
    }

    fun isBlockedFlow(userId: String): Flow<Boolean> = db.blockQueries.isBlocked(userId).asFlow().mapToOne(Dispatchers.IO)

    /** The blocked ids as a set, for the suppression the member list applies row by row. */
    fun blockedIdsFlow(): Flow<Set<String>> = allFlow().map { rows -> rows.mapTo(mutableSetOf()) { it.user_id } }

    /**
     * Block, then mirror. The request first: the local row is a cache of a server fact, and
     * writing it before the server agreed would show an Unblock affordance for a block that
     * does not exist — the one state worse than either, because the user believes a control
     * they can see has taken effect.
     *
     * Online-only and never through the outbox, on the folder rule's argument: a block that
     * drains three hours later is a safety control the user believed was already on.
     */
    suspend fun block(userId: String, now: Long) {
        api.block(userId)
        write.write { db.blockQueries.upsertBlock(userId, now) }
    }

    /**
     * Unblock, then mirror; same ordering, same reason. Idempotent end to end: a zero-row
     * `DELETE` for someone who was not blocked is the end state, not an error.
     */
    suspend fun unblock(userId: String) {
        api.unblock(userId)
        write.write { db.blockQueries.deleteBlock(userId) }
    }

    /**
     * Reconcile the mirror against `GET /blocks`.
     *
     * A whole-table replace, legal for the folder strip's reason: the response is the complete
     * list — there is no `removed` key and no cursor, because a human's block list is tens of
     * rows — so a block cleared on another device disappears by not being in the array rather
     * than by a deletion this device has to be told about. One transaction, so a reader never
     * sees the empty half.
     */
    suspend fun refresh() {
        val response = api.blocks()
        write.transaction {
            db.blockQueries.allBlocks().executeAsList().forEach { db.blockQueries.deleteBlock(it.user_id) }
            response.blocks.forEach {
                db.blockQueries.upsertBlock(it.userId, Timestamps.parseMillisOr(it.createdAt, 0L))
            }
        }
    }
}
