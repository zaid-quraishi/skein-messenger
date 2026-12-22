package chat.skein.sync

import chat.skein.ClientLog
import chat.skein.data.ConversationRepository
import chat.skein.data.MessageRepository
import chat.skein.data.Preview
import chat.skein.data.SessionStore
import chat.skein.data.SyncKeys
import chat.skein.data.TransactionRunner
import chat.skein.data.applySystemEvents
import chat.skein.data.namesUnknownUser
import chat.skein.data.toLocal
import chat.skein.db.SkeinDb
import chat.skein.debug.HaltPoints
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
import chat.skein.net.SyncCursor
import chat.skein.platform.Clock
import chat.skein.platform.Notifier
import chat.skein.platform.clear
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

enum class SyncReason { ColdStart, SocketSubscribed, Foreground, Push, Gap }

/**
 * Cursors live on the `conversation` row next to the server's `last_rev`, not in a separate
 * `sync_cursors` table — there is already exactly one row per conversation, and absence of a
 * row simply means `since_rev: 0`.
 */
class SyncEngine(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val api: SkeinApi,
    private val conversations: ConversationRepository,
    private val messages: MessageRepository,
    private val session: SessionStore,
    private val clock: Clock,
    /**
     * Read through a lambda for [chat.skein.AppContainer]'s own reason: the notifier needs a
     * `Context` and is assigned after construction, so holding the instance here would capture
     * [chat.skein.platform.Notifier.NoOp] forever.
     */
    private val notifier: () -> Notifier = { Notifier.NoOp },
    /**
     * The `401` handler: the same route [chat.skein.outbox.Sender]'s own
     * `OutboxEffect.ClearSession` already sends a revoked outbox call to.
     */
    private val onUnauthenticated: suspend () -> Unit = {},
    /** Where [requestMetadataRefresh]'s one loop runs — `AppContainer.appScope`. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val syncMutex = Mutex()

    /** [requestMetadataRefresh]'s queue: conflated, so a burst leaves at most one waiting. */
    private val metadataRefreshes = Channel<Unit>(Channel.CONFLATED)
    private val metadataLoopStarted = MutableStateFlow(false)

    /**
     * Pull the conversation delta soon: a `conv.changed` frame, or a message into a request or
     * pending chat. Coalesced — one run in flight and at most one queued — and each run waits
     * a random 0–1000 ms first, so a 500-member group renamed at once does not arrive at the
     * server in the same instant. The delta stays the only source of truth; this only makes it
     * arrive now instead of at the next foreground.
     */
    fun requestMetadataRefresh() {
        if (metadataLoopStarted.compareAndSet(false, true)) {
            scope.launch {
                for (ignored in metadataRefreshes) {
                    delay(Random.nextLong(METADATA_JITTER_MS + 1))
                    refreshConversations()
                }
            }
        }
        metadataRefreshes.trySend(Unit)
    }

    suspend fun clearIfRead(conversationId: String) = clearIfRead(listOf(conversationId))

    /**
     * [clearIfRead] for a batch — a delta page — in one notifier call, so the group summary is
     * settled once per page rather than once per chat.
     */
    suspend fun clearIfRead(conversationIds: Collection<String>) {
        val me = session.peek()?.userId ?: return
        val read = conversationIds.filter { messages.newestUnread(it, me, 1).isEmpty() }
        if (read.isNotEmpty()) notifier().clear(read)
    }

    /**
     * One group's roster, now: a system line named someone this device holds no profile for,
     * and the roster response carries the profiles.
     */
    suspend fun refreshRoster(conversationId: String) = fetchRosters(listOf(conversationId))

    /**
     * The policy version the chat list's notice shows, or `null`.
     *
     * [conversationDelta] owns it: a page naming `policy_version` sets it, and a page without
     * the key clears it. The server names the version on every page for as long as the account
     * owes it, so a page without it is the server saying nothing is owed — another device has
     * recorded, or nothing ever was. The one exception: a page naming the version this session
     * has already posted leaves the notice as it is, so a delta that raced the post cannot
     * bring back a notice the reader has closed.
     */
    private val _policyNotice = MutableStateFlow<Int?>(null)
    val policyNotice: StateFlow<Int?> = _policyNotice.asStateFlow()

    /**
     * The version this session has posted to `POST /me/consent`, so a redraw, a second touch
     * or a return to the chat list never posts it twice.
     */
    private val policyPosted = MutableStateFlow<Int?>(null)

    /**
     * The reader used the app while the notice was on screen: that is the "continued use" the
     * policy page says counts as agreement, so this is where agreement to the shown version is
     * recorded — once, in the background, with no tap of its own.
     *
     * Called only from the chat list (a touch on it, or the close button), never from a sync,
     * which is why a push wake records nothing. A no-op when no notice is shown or its version
     * is already posted. A failed post clears [policyPosted] AND hides the notice: the account
     * still owes, the next delta naming the version shows it again, and the next use after
     * that posts again. Hiding it is what keeps a failing server from being asked on every
     * touch.
     */
    fun policyUsed(scope: CoroutineScope) {
        val version = _policyNotice.value ?: return
        val prior = policyPosted.value
        if (prior == version || !policyPosted.compareAndSet(prior, version)) return
        scope.launch {
            runCatching { api.recordConsent(version) }.onFailure {
                if (it is CancellationException) throw it
                if (policyPosted.compareAndSet(version, null)) _policyNotice.compareAndSet(version, null)
            }
        }
    }

    /**
     * The notice's close button: hides it. Records nothing itself —
     * `ChatListViewModel.policyDismissed` calls [policyUsed] first, since a close is use.
     */
    fun dismissPolicyNotice() {
        _policyNotice.value = null
    }

    /**
     * The session ended (sign-out, revocation, deletion, a `401`): the next account in this
     * process must not inherit this one's notice, or post it under its own token.
     */
    fun forgetPolicyNotice() {
        _policyNotice.value = null
        policyPosted.value = null
    }

    private suspend fun handleIfUnauthenticated(source: String, t: Throwable): Boolean {
        if (t is SkeinApiException && t.status == 401) {
            ClientLog.sink("SkeinSync", "$source: 401, ending session")
            session.clear()
            onUnauthenticated()
            return true
        }
        return false
    }

    suspend fun syncOnce(reason: SyncReason) {
        val me = session.peek()?.userId ?: return
        syncMutex.withLock {
            // Jitter the first request after a reconnect so a herd recovering from a deploy
            // does not arrive in lockstep.
            if (reason == SyncReason.SocketSubscribed) delay(Random.nextLong(RECONNECT_JITTER_MS))

            // Reconnect order is not negotiable: metadata delta first, then /sync with a cursor
            // for every conversation now known. Running /sync first means a conversation the
            // client was added to while offline has no cursor and no local row to render into.
            /*
             * Both halves are non-fatal on purpose -- a failed metadata delta must not stop the
             * message delta, and neither must crash a wake. But swallowing the throwable
             * silently made a sync that always failed indistinguishable from a sync that ran
             * and found nothing: no messages arrived, no cursor moved, and nothing anywhere
             * said why. Logging costs nothing and changes no behaviour.
             */
            runCatching { conversationDelta(me) }.onFailure {
                if (it is CancellationException) throw it
                if (handleIfUnauthenticated("conversationDelta", it)) return
                ClientLog.sink("SkeinSync", "conversationDelta failed: ${it::class.simpleName}: ${it.message}")
            }
            runCatching { messageDelta(me) }.onFailure {
                if (it is CancellationException) throw it
                if (handleIfUnauthenticated("messageDelta", it)) return
                ClientLog.sink("SkeinSync", "messageDelta failed: ${it::class.simpleName}: ${it.message}")
            }

            session.put(SyncKeys.LAST_SYNC_AT, clock.nowMillis().toString())
        }
    }

    /** Single-conversation sync: the FCM wake path and the gap-detection path. */
    suspend fun syncConversation(conversationId: String) {
        val me = session.peek()?.userId ?: return
        syncMutex.withLock {
            val row = write.write { db.conversationQueries.byId(conversationId).executeAsOneOrNull() }
            var sinceRev = row?.last_synced_rev ?: 0L
            var guard = 0
            while (guard++ < MAX_PAGES) {
                val response = api.sync(listOf(SyncCursor(conversationId, sinceRev)))
                if (response.dropped.contains(conversationId)) return@withLock
                val batch = response.batches.firstOrNull { it.cid == conversationId } ?: return@withLock
                if (batch.messages.isEmpty()) {
                    repairIfCursorAhead(conversationId, sinceRev, batch.lastRev)
                    return@withLock
                }
                applyBatch(me, batch)
                sinceRev = batch.lastRev
                if (!batch.hasMore) break
            }
            advanceDelivered(conversationId)
        }
    }

    /**
     * The metadata delta on its own — the repair for first sight of an unknown conversation
     * over the socket. Cursor-based like every other call to it, so it costs one request
     * returning only what changed, and it takes the same mutex so it cannot interleave with a
     * sync already in flight.
     */
    suspend fun refreshConversations() {
        val me = session.peek()?.userId ?: return
        syncMutex.withLock {
            runCatching { conversationDelta(me) }.onFailure {
                if (it is CancellationException) throw it
                ClientLog.sink("SkeinSync", "refreshConversations failed: ${it::class.simpleName}: ${it.message}")
            }
        }
    }

    private suspend fun conversationDelta(me: String) {
        var since = session.get(SyncKeys.CONVERSATIONS_SINCE)
        var guard = 0
        while (guard++ < MAX_PAGES) {
            val response = api.conversationDelta(since)
            val needsRoster = conversations.applyDelta(
                me = me,
                users = response.users,
                conversations = response.conversations,
                removed = response.removed,
                nextSince = response.nextSince,
                // Always non-null on this path, and that is the point: the array is complete on
                // every page of every response, so passing it is what makes the whole-table
                // replace legal. `applyOne` passes nothing, because one conversation from a
                // find-or-create carries no folder set to be authoritative about — see
                // `applyDelta`.
                folders = response.folders,
            )
            response.removed.forEach { notifier().deleteConversationChannel(it) }
            clearIfRead(response.conversations.map { it.id })
            when (val owed = response.policyVersion) {
                null -> _policyNotice.value = null
                policyPosted.value -> Unit
                else -> _policyNotice.value = owed
            }
            fetchRosters(needsRoster)
            since = response.nextSince ?: break
            if (!response.hasMore) break
        }
    }

    /**
     * First sight of a group: one `GET …/participants` per group the store reports as new or
     * roster-less. A group's delta row carries only the requester's own participant row —
     * constant in N instead of ~95 KB per poll at N = 500 — so the roster is fetched once here,
     * maintained thereafter from the membership system messages, and re-fetched whenever the
     * member-list screen opens.
     *
     * Non-fatal per conversation. A failed roster fetch leaves `member_count` at 0, which is
     * exactly the condition that asks for it again on the next delta: the retry is the existing
     * mechanism, not a new one.
     */
    private suspend fun fetchRosters(conversationIds: List<String>) {
        conversationIds.forEach { cid ->
            runCatching {
                val roster = api.participants(cid)
                conversations.applyRoster(cid, roster.participants, roster.users)
            }.onFailure {
                if (it is CancellationException) throw it
                ClientLog.sink("SkeinSync", "roster fetch failed for $cid: ${it::class.simpleName}: ${it.message}")
            }
        }
    }

    private suspend fun messageDelta(me: String) {
        var progressed = true
        var guard = 0
        while (progressed && guard++ < MAX_PASSES) {
            progressed = false
            // Twenty x 200 bounds the worst-case response at ~4000 rows / 1–2 MB, which keeps
            // a single request inside a normal PHP-FPM timeout.
            val stale = conversations.staleCursors(STALE_BATCH)
            if (stale.isEmpty()) break
            val cursors = stale.map { SyncCursor(it.id, it.last_synced_rev) }
            val response = api.sync(cursors, SYNC_LIMIT)

            for (batch in response.batches) {
                if (batch.messages.isEmpty()) {
                    // An empty batch is terminal: last_rev equals the conversation's current
                    // revision, has_more is false, and the cursor is left unchanged. Not an
                    // error, not a reason to re-request.
                    val local = cursors.firstOrNull { it.cid == batch.cid }?.sinceRev ?: 0L
                    repairIfCursorAhead(batch.cid, local, batch.lastRev)
                    continue
                }
                applyBatch(me, batch)
                progressed = true

                // The per-conversation has_more loop: one conversation's has_more never
                // governs whether another continues.
                var hasMore = batch.hasMore
                var sinceRev = batch.lastRev
                var inner = 0
                while (hasMore && inner++ < MAX_PAGES) {
                    val next = api.sync(listOf(SyncCursor(batch.cid, sinceRev)), SYNC_LIMIT)
                    val nextBatch = next.batches.firstOrNull { it.cid == batch.cid } ?: break
                    if (nextBatch.messages.isEmpty()) break
                    applyBatch(me, nextBatch)
                    sinceRev = nextBatch.lastRev
                    hasMore = nextBatch.hasMore
                }
                advanceDelivered(batch.cid)
            }

            if (response.deferred.isNotEmpty()) progressed = true
            response.dropped.forEach { cid ->
                write.transaction {
                    db.participantQueries.deleteByConversation(cid)
                    db.messageQueries.deleteByConversation(cid)
                    db.conversationQueries.deleteById(cid)
                }
            }
        }
    }

    /**
     * Apply the batch and advance its cursor inside the same transaction. Same-transaction
     * removes the window where the batch is committed and the cursor is not — one fewer state
     * to reason about and one fewer thing that can go wrong.
     *
     * The cursor advances to the batch's reported `last_rev`, never to the conversation's
     * server head and never by counting revisions.
     */
    private suspend fun applyBatch(me: String, batch: chat.skein.net.SyncBatch) {
        // The point at which a sync batch is "received": the response has arrived from the
        // server and is about to be committed, but is not durable yet.
        HaltPoints.haltIfArmed(HaltPoints.SYNC_BATCH_RECEIVED)
        write.transaction {
            db.conversationQueries.insertStubIfAbsent(batch.cid, "dm")
            // Batch order is NOT display order: batches are ordered by `rev`, so an edit at
            // seq 12 can follow a new message at seq 501. Position is never derived from batch
            // order — after applying, the conversation renders by `seq` ascending.
            val local = batch.messages.map { wire ->
                /* The null_created_at trap, ON the live PATH. */
                if (wire.seq != null && chat.skein.data.Timestamps.parseMillis(wire.createdAt) == null) {
                    ClientLog.sink(
                        "SkeinSync",
                        "null_created_at cid=${batch.cid} server_id=${wire.id} seq=${wire.seq} " +
                            "rev=${wire.rev} type=${wire.type} raw=${wire.createdAt ?: "<absent>"}",
                    )
                }
                // Reconciles the client's own messages by `client_id`: a batch row carrying a
                // client_id matching an existing local row updates that row in place rather
                // than inserting a second one. Same upsertFromServer, no separate code path.
                wire.toLocal(batch.cid).also {
                    messages.upsertFromServerInTransaction(
                        it,
                        wire.attachment,
                        wire.reactions,
                        wire.linkPreview,
                        wire.poll,
                        wire.mentions,
                        wire.pinned,
                        wire.contact,
                        wire.location,
                        wire.expiresAt,
                        wire.sticker,
                    )
                }
            }
            // Roster effects are applied in `seq` order, NOT batch order — see
            // applySystemEvents. This narrows the gap between roster snapshots; it never
            // replaces one.
            db.applySystemEvents(batch.cid, local, clock.nowMillis())
            val newest = batch.messages.filter { it.seq != null }.maxByOrNull { it.seq ?: 0L }
            // Falls back to device time only if the server somehow omitted (or sent an
            // unparseable) `created_at` — never a literal null.
            val batchAt = chat.skein.data.Timestamps.parseMillis(newest?.createdAt) ?: clock.nowMillis()
            if (newest?.seq != null) {
                val attachment = newest.attachment
                db.conversationQueries.applyNew(
                    seq = newest.seq ?: 0L,
                    // The server's marker, not the body alone: a cold start's sync re-served
                    // my voice note and set the row's preview back to NULL.
                    preview = Preview.forMessage(
                        newest.type,
                        newest.body,
                        attachment?.kind,
                        animated = attachment?.animated == true,
                        borderless = attachment?.borderless == true,
                        deleted = newest.deletedAt != null,
                    ),
                    senderId = newest.senderId,
                    at = batchAt,
                    rev = newest.rev,
                    id = batch.cid,
                )
            }
            if (batch.lastSeq > 0) {
                // applyBatchCounters, NOT applyAck: the ack statement also advances
                // local_read_seq, and a batch of other people's messages must never mark
                // itself read -- see Conversation.sq's applyBatchCounters header for the three
                // silent failures that riding applyAck here caused.
                db.conversationQueries.applyBatchCounters(batch.lastSeq, batch.lastRev, batchAt, batch.cid)
            }
            db.conversationQueries.setSyncedRev(batch.lastRev, batch.cid)
            batch.messages.filter { it.senderId == me }.mapNotNull { it.seq }.maxOrNull()?.let {
                db.conversationQueries.clearMarkIfOwnMessageAdvances(batch.cid, it)
                db.conversationQueries.setLocalReadSeq(it, batch.cid)
            }
        }
        ClientLog.syncApplied(batch.cid, batch.messages.size, batch.lastRev, batch.hasMore)
        HaltPoints.haltIfArmed(HaltPoints.SYNC_BATCH_COMMITTED)
        if (batch.messages.any { it.senderId == me && it.seq != null }) clearIfRead(batch.cid)
        val systemBodies = batch.messages.filter { it.type == SYSTEM }.map { it.body }
        if (systemBodies.isNotEmpty() && write.write { db.namesUnknownUser(batch.cid, systemBodies) }) refreshRoster(batch.cid)
    }

    private suspend fun repairIfCursorAhead(cid: String, localRev: Long, serverRev: Long) {
        if (serverRev < localRev) conversations.setSyncedRevClamped(cid, serverRev)
    }

    /**
     * The delivered watermark: after every sync completion and after each `msg.new`, post
     * `max(seq)` stored locally for that conversation. Idempotent and monotonic; the server
     * ignores a lower value and clamps a higher one to `last_seq`.
     */
    suspend fun advanceDelivered(conversationId: String) {
        val seq = messages.maxSeq(conversationId)
        if (seq <= 0) return
        runCatching { api.advanceDelivered(conversationId, seq) }
            .onSuccess { ClientLog.deliveredAdvanced(conversationId, seq) }
            .onFailure { if (it is CancellationException) throw it }
    }

    /**
     * The read watermark. No outbox row, no retry policy, no ordering concerns — it is
     * self-healing by recomputation. Advancement is bulk: viewing many unread messages
     * produces one advance carrying one timestamp.
     */
    suspend fun pushReadWatermark(conversationId: String) {
        val seq = write.write { db.conversationQueries.byId(conversationId).executeAsOneOrNull()?.local_read_seq } ?: return
        if (seq <= 0) return
        runCatching { api.advanceRead(conversationId, seq) }
            .onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Mark as unread: a flag, never a backward watermark move. Durable: the local write and a
     * `conv.set_marked` row commit together, so a mark made offline reaches the server when
     * the network returns.
     */
    suspend fun markUnread(conversationId: String) {
        conversations.setMarked(conversationId, marked = true)
    }

    /**
     * Mark as read: read to the end and clear the flag, through the same durable row, which
     * replaces a queued Mark as unread (the server clamps the read, and clears its own flag
     * even when the seq moves nothing); then clear the shade.
     */
    suspend fun markRead(conversationId: String) {
        conversations.setMarked(conversationId, marked = false)
        notifier().clear(conversationId)
    }

    /**
     * Optionally advance `last_synced_rev` from a send acknowledgement without a round trip,
     * but only when `ack.rev == last_synced_rev + 1`. Any other value would skip rows written
     * between the cursor and the ack.
     */
    suspend fun advanceCursorFromAck(conversationId: String, ackRev: Long) = write.write {
        val row = db.conversationQueries.byId(conversationId).executeAsOneOrNull() ?: return@write
        if (ackRev == row.last_synced_rev + 1) db.conversationQueries.setSyncedRev(ackRev, conversationId)
    }

    private companion object {
        const val STALE_BATCH = 20L
        const val SYNC_LIMIT = 200
        const val MAX_PAGES = 200
        const val MAX_PASSES = 50
        const val RECONNECT_JITTER_MS = 2_000L
        const val METADATA_JITTER_MS = 1_000L
        const val SYSTEM = "system"
    }
}
