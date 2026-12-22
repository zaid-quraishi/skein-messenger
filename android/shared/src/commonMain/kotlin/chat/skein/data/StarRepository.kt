package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.ClientLog
import chat.skein.db.SkeinDb
import chat.skein.debug.HaltPoints
import chat.skein.net.OpType
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinJson
import chat.skein.net.StarPayload
import chat.skein.platform.Clock
import chat.skein.platform.OutboxScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * The private star: the mark, the mirror it is drawn from, and the Starred screen's two
 * halves.
 *
 * It was one, and it read as one only because a star hangs off a message. Everything else
 * about it is its own concern: a per-user, per-device private mark that no other participant
 * may ever see, a `starred` table nothing else in the client writes, a screen of its own, and
 * the one reconcile that gives that screen its server half.
 *
 * The split is also what put [MessageRepository] back under detekt's `LargeClass` ceiling, and
 * the group was chosen for the paragraph above rather than for its size: a cut through the
 * twelve compose paths would have been the same number of lines and no boundary at all.
 */
class StarRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    private val clock: Clock,
    private val scheduler: OutboxScheduler,
    /** The conversations locked on this device. */
    private val locked: StateFlow<Set<String>> = MutableStateFlow(emptySet()),
    /**
     * `true` while a decoy session is open — see [ConversationRepository]'s identical
     * parameter for the full argument.
     */
    private val decoy: Flow<Boolean> = MutableStateFlow(false),
    private val wake: () -> Unit,
) {
    /**
     * Set ([starred] true) or clear ([starred] false) this user's private mark on one message —
     * a desired end state, never a toggle.
     *
     * This is [MessageRepository.react] with a boolean in place of the emoji and it is
     * deliberately the same shape line for line: one transaction, so the marker and the queue
     * entry commit together or not at all; the local row written optimistically alongside the
     * outbox row; the commit as the durability point; [scheduler] and [wake] only after it.
     * Returns false when nothing was queued.
     */
    suspend fun star(localId: String, starred: Boolean): Boolean {
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(StarPayload.serializer(), StarPayload(starred))

        val queued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
            if (row.server_id == null || row.deleted_at != null) return@transaction false
            // Optimistic, and in the SAME transaction as the queue row, so the bubble's marker
            // appears in the frame the user tapped it. The device clock is a first-frame value
            // that [reconcileStarred] settles; nothing reads it but the local list's ordering,
            // because presence — not the instant — is the mark.
            if (starred) db.starredQueries.star(localId, now) else db.starredQueries.unstar(localId)
            db.outboxQueries.enqueueOrReplace(OpType.MSG_STAR, localId, row.conversation_id, payload, 0L, now)
            true
        } // ← durable HERE: the marker and the queue entry commit together or not at all.

        if (!queued) return false

        // The same `outbox_committed` point `react` arms, at the same place in the same order:
        // after the commit, before the scheduler and before any network attempt. Placed after
        // the `queued` check because a refused star committed nothing to halt on the far side
        // of.
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * The Starred screen's local half: the mirror this device holds, joined to the messages it
     * names, newest message first.
     *
     * Projected onto [SearchHit] and not onto a type of its own, because the screen renders
     * these through the same result card the search results use and taps them into the same
     * `ConversationRoute(cid, jumpToSeq, jumpToServerId)` expression. One card, one jump, one
     * merge — and [SearchRepository.merge] then works on this list unmodified.
     */
    fun starredFlow(limit: Long = STARRED_PAGE): Flow<List<SearchHit>> =
        db.starredQueries.starredPage(beforeAt = null, beforeId = null, limit = limit)
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.map { row ->
                    SearchHit(
                        key = row.server_id ?: row.local_id,
                        conversationId = row.conversation_id,
                        localId = row.local_id,
                        serverId = row.server_id,
                        senderId = row.sender_id,
                        body = row.body,
                        createdAt = row.created_at,
                        seq = row.seq,
                    )
                }
            }
            .combine(locked) { hits, lockedIds -> hits.filter { it.conversationId !in lockedIds } }
            .combine(decoy) { hits, isDecoy -> if (isDecoy) emptyList() else hits }

    /**
     * The Starred screen's server half, and the reconcile of the local mirror in the same pass.
     *
     * `GET /starred` answers `{cid, message}` entries whose `message` is byte-identical to a
     * `/sync` batch row, so this decodes through [chat.skein.net.SearchResponse] — search's own
     * type — and the returned hits merge with [starredFlow]'s by [SearchRepository.merge] with
     * no second renderer and no second decoder.
     */
    suspend fun reconcileStarred(): List<SearchHit> {
        val page = runCatching { api.starred() }
            .onFailure {
                if (it is CancellationException) throw it
                ClientLog.sink(ClientLog.TAG_SEARCH, "starred.reconcile failed: ${it::class.simpleName}")
            }
            .getOrNull() ?: return emptyList()

        write.transaction {
            page.results.forEach { entry ->
                // `clientId ?: id` is `Mappers.toLocal`'s own derivation, quoted rather than
                // re-invented: a message's local identity is stable across its
                // acknowledgement, which is the whole reason `starred` is keyed on it.
                val localId = entry.message.clientId ?: entry.message.id
                db.starredQueries.star(localId, Timestamps.parseMillis(entry.message.createdAt) ?: clock.nowMillis())
            }
        }

        // `localId` and `seq` are omitted — null by construction, exactly as a server-only
        // search hit's are: this half says nothing about whether the device holds the row, and
        // where it does, [SearchRepository.merge] replaces the entry with the local one, which
        // carries both. Where it does not, the null `seq` is what the card renders "not on
        // this device yet" from and what makes the jump travel by server id.
        return page.results.map { entry ->
            SearchHit(
                key = entry.message.id,
                conversationId = entry.message.conversationId ?: entry.cid,
                serverId = entry.message.id,
                senderId = entry.message.senderId,
                body = entry.message.body,
                createdAt = Timestamps.parseMillis(entry.message.createdAt),
            )
        }
            .filter { it.conversationId !in locked.value }
    }

    companion object {
        /**
         * The Starred screen's page size — [SearchRepository.PAGE], shared rather than copied.
         *
         * `GET /starred` reads the server's `skein.search.page_size` for its own bound, so the
         * two halves of this list are the same length for the same reason the two halves of a
         * search result are: neither may be the short one.
         */
        const val STARRED_PAGE: Long = SearchRepository.PAGE
    }
}
