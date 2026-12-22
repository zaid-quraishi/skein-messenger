package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import chat.skein.db.ChatList
import chat.skein.db.Folder
import chat.skein.db.SkeinDb
import chat.skein.net.MarkPayload
import chat.skein.net.OpType
import chat.skein.net.SkeinJson
import chat.skein.net.WireConversation
import chat.skein.net.WireFolder
import chat.skein.net.WireParticipant
import chat.skein.net.WireUser
import chat.skein.platform.Clock
import chat.skein.platform.OutboxScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ArchivedSummary(val any: Boolean, val unreadChats: Int)

class ConversationRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val clock: Clock,
    /** Reboot survival for the two `conv.*` ops, armed only after their commit. */
    private val scheduler: OutboxScheduler,
    /** The conversations locked on this device, as a live set. */
    private val locked: StateFlow<Set<String>> = MutableStateFlow(emptySet()),
    /**
     * `true` while a decoy session is open — the producer backstop, generalised from [locked]'s
     * all-BUT-a-set to ALL.
     */
    private val decoy: Flow<Boolean> = MutableStateFlow(false),
    private val wake: () -> Unit,
) {
    /**
     * Reads go through `.asFlow().mapToList(Dispatchers.IO)` — never on Main.
     *
     * The three filters are the tab strip: one statement with different arguments, never a
     * second query and never a second ordering authority. All three are defaulted to the All
     * tab, so every existing caller is byte-identical in behaviour to before they existed.
     */
    fun chatListFlow(
        me: String,
        archived: Boolean = false,
        folderId: String? = null,
        unreadOnly: Boolean = false,
        limit: Long = CHAT_LIST_LIMIT,
        lockedChats: LockedChats = LockedChats.Hide,
        requests: Boolean = false,
    ): Flow<List<ChatList>> = db.conversationQueries
        .chatList(me, if (archived) 1L else 0L, folderId, if (unreadOnly) 1L else 0L, if (requests) 1L else 0L, limit)
        .asFlow()
        .mapToList(Dispatchers.IO)
        .combine(locked) { rows, lockedIds ->
            when (lockedChats) {
                LockedChats.Hide -> rows.filter { it.id !in lockedIds }
                LockedChats.Only -> rows.filter { it.id in lockedIds }
            }
        }
        .combine(decoy) { rows, isDecoy -> if (isDecoy) emptyList() else rows }

    /**
     * How a caller wants locked conversations treated.
     *
     * [Hide] is the default, and the default is the whole point: a surface added later gets the
     * safe behaviour without its author having to know this feature exists. [Only] is the
     * deliberate opt-in the locked surface itself makes, and it is the one caller in the
     * product allowed to say it.
     */
    enum class LockedChats { Hide, Only }

    fun archivedSummaryFlow(me: String): Flow<ArchivedSummary> = chatListFlow(me, archived = true).map { rows ->
        ArchivedSummary(any = rows.isNotEmpty(), unreadChats = rows.count { it.unread > 0 || it.marked_unread == 1L })
    }

    /**
     * How many chats the Unread tab holds: its own rows counted, so the number on the chip is
     * exactly how many rows a tap shows, muted chats and marked chats included, and never a
     * locked chat or anything under decoy.
     */
    fun unreadChatsFlow(me: String): Flow<Long> = chatListFlow(me, unreadOnly = true).map { it.size.toLong() }

    /**
     * The instant mutes are judged against: now, and again each time the soonest of my mutes
     * ends — never frozen, and never a poll while nothing is due to end. Restarts whenever a
     * mute is set or cleared.
     */
    fun muteClockFlow(me: String): Flow<Long> = db.participantQueries.muteEnds(me).asFlow().mapToList(Dispatchers.IO)
        .flatMapLatest { ends ->
            flow {
                while (true) {
                    val now = clock.nowMillis()
                    emit(now)
                    val next = ends.filter { it > now }.minOrNull() ?: awaitCancellation()
                    delay((next - now + 1).coerceIn(MIN_TICK_MS, MAX_TICK_MS))
                }
            }
        }

    /**
     * How many conversations are waiting under Requests — the destination row's number: it
     * renders at the top of the All tab before the list behind it is opened, so the count has
     * to exist without the SCREEN — which is not the same as existing without the QUERY, and
     * that distinction is the whole of the fix.
     */
    fun requestCountFlow(me: String): Flow<Long> = chatListFlow(me, requests = true).map { it.size.toLong() }

    /**
     * The ids this device holds a conversation row for, so the lock repository can prune a
     * locked id whose conversation is gone (left, removed, or never synced here).
     */
    suspend fun existingIds(ids: Set<String>): Set<String> = write.write {
        ids.filterTo(mutableSetOf()) { db.conversationQueries.byId(it).executeAsOneOrNull() != null }
    }

    /**
     * The tab strip's folders, in `(position, id)` order — the server's own `folders_user_idx`
     * ordering and its reorder statement's `ORDER BY`, character for character, so two devices
     * holding the same set render the same strip.
     *
     * `position` alone is not a total order (a partial reorder can legitimately leave two
     * folders at one position), which is what `id` is the tie-break for.
     */
    fun foldersFlow(): Flow<List<Folder>> = db.folderQueries.foldersInOrder().asFlow().mapToList(Dispatchers.IO)
        .combine(decoy) { rows, isDecoy -> if (isDecoy) emptyList() else rows }

    suspend fun byId(id: String) = write.write { db.conversationQueries.byId(id).executeAsOneOrNull() }

    suspend fun localReadSeq(id: String): Long = write.write {
        db.conversationQueries.byId(id).executeAsOneOrNull()?.local_read_seq ?: 0L
    }

    /**
     * The conversation metadata delta, applied in one transaction: users, conversations,
     * participants and the new cursor commit together or not at all.
     *
     * `removed` is applied before `conversations`. The server never puts an id in both lists,
     * so today the order is unobservable — which is exactly why it should be the safe one now
     * rather than after a future server change makes it matter. With this order the surviving
     * state for a contradictory payload is "present", and a conversation that is wrongly
     * present is a stale row the next delta corrects; one that is wrongly deleted has taken its
     * local messages with it.
     */
    suspend fun applyDelta(
        me: String,
        users: List<WireUser>,
        conversations: List<WireConversation>,
        removed: List<String>,
        nextSince: String?,
        folders: List<WireFolder>? = null,
    ): List<String> = write.transaction {
        val now = clock.nowMillis()
        val needsRoster = mutableListOf<String>()
        folders?.let { wire ->
            db.folderQueries.replaceFoldersDelete()
            wire.forEach { db.folderQueries.insertFolder(it.id, it.name, it.position) }
        }
        users.forEach { wire ->
            val u = wire.toLocal()
            // `wire.deleted`, not `u.deleted` — `toLocal()` deliberately does not carry the
            // tombstone marker, so this is the one place it crosses from wire to row.
            db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, if (wire.deleted) 1L else 0L)
        }
        removed.forEach { cid ->
            db.participantQueries.deleteByConversation(cid)
            db.messageQueries.deleteByConversation(cid)
            db.conversationQueries.deleteById(cid)
        }
        conversations.forEach { wire ->
            val c = wire.toLocal()
            /*
             * Read BEFORE the write: first sight of a group is "no local row", and a row
             * created as a `msg.new` stub is "member_count = 0". Both mean the same thing —
             * this device has never held this group's roster — and both are one fetch away
             * from being fixed. Thereafter the roster is maintained from the membership system
             * messages and re-fetched when the member-list screen opens, so a divergence
             * caused by a missed kind is bounded by "the next time anyone looks" and never
             * affects message correctness.
             */
            val existing = db.conversationQueries.byId(c.id).executeAsOneOrNull()
            if (c.type == GROUP && (existing == null || existing.member_count == 0L)) needsRoster += c.id
            db.conversationQueries.upsertConversation(
                id = c.id,
                type = c.type,
                title = c.title,
                avatarUrl = c.avatarUrl,
                lastSeq = c.lastSeq,
                lastRev = c.lastRev,
                lastMessageAt = c.lastMessageAt,
                preview = c.preview,
                senderId = c.senderId,
                memberCount = c.memberCount,
                minReadSeq = c.minReadSeq,
                minDeliveredSeq = c.minDeliveredSeq,
                folderId = c.folderId,
                archivedAt = c.archivedAt,
                disappearSeconds = c.disappearSeconds,
                membersCanSend = c.membersCanSend,
                membersCanEditInfo = c.membersCanEditInfo,
                request = c.request,
                pending = c.pending,
            )
            // Mark as unread: verbatim, `folder_id`'s rule — the delta is authoritative for my
            // own row. Its own statement so the upsert's many callers keep their signature;
            // same transaction, same effect.
            db.conversationQueries.setMarkedUnread(if (wire.markedUnread) 1L else 0L, c.id)
            // One row for a group (the requester's own), both rows for a DM — the shape is
            // identical, so this loop needed no change for groups.
            wire.participants.forEach { wp ->
                val p = wp.toLocal(c.id, now)
                db.participantQueries.upsertParticipant(
                    cid = p.conversationId,
                    userId = p.userId,
                    role = p.role,
                    joinedAt = p.joinedAt,
                    lastReadSeq = p.lastReadSeq,
                    lastReadAt = p.lastReadAt,
                    lastDeliveredSeq = p.lastDeliveredSeq,
                    lastDeliveredAt = p.lastDeliveredAt,
                )
                if (p.userId == me) db.conversationQueries.setLocalReadSeq(p.lastReadSeq, c.id)
            }
            /*
             * The requester's own pin and mute, from the TOP-LEVEL fields where the serialiser
             * has always emitted them: verbatim onto the self row and only the self row, by the
             * rule `folder_id`/`archived_at` already follow — the delta is authoritative for
             * the requester's own settings.
             */
            db.participantQueries.setPinned(c.pinned, c.id, me)
            db.participantQueries.setMuted(c.mutedUntil, c.id, me)
            /*
             * The cross-device draft, and the one per-participant field on this payload that is
             * not written verbatim.
             */
            val decision = DraftSync.decide(
                served = c.draft,
                servedAt = c.draftUpdatedAt,
                localAt = existing?.draft_updated_at,
                localSynced = existing?.draft_synced == 1L,
                focused = focusedComposer.value == c.id,
            )
            when (decision) {
                is DraftSync.Decision.Apply -> db.conversationQueries.applyDraft(decision.draft, decision.updatedAt, 1L, c.id)
                DraftSync.Decision.Clear -> db.conversationQueries.applyDraft(null, null, 0L, c.id)
                DraftSync.Decision.Keep -> Unit
            }
        }
        // Persist `next_since`, NOT `server_time`. The server's one-second safety margin is
        // what makes re-delivery of a handful of rows harmless; an exact now() cursor lets
        // rows written either side of the read snapshot straddle the boundary and permanently
        // mislabels a conversation.
        nextSince?.let { db.syncStateQueries.put(SyncKeys.CONVERSATIONS_SINCE, it) }
        needsRoster
    }

    /**
     * Applies one conversation + its users, e.g. the find-or-create response.
     *
     * Passes no folder array, which is not an omission: this response carries one conversation
     * and no folder set, and `emptyList()` here would wipe the strip on every `POST
     * /conversations`. See [applyDelta] for the null-versus-empty contract.
     */
    suspend fun applyOne(me: String, conversation: WireConversation, users: List<WireUser>): List<String> =
        applyDelta(me, users, listOf(conversation), emptyList(), null)

    /**
     * The roster snapshot: the participant SET for one conversation, replaced rather than
     * merged, together with the profiles it needs — in one write, so the roster and the names
     * it renders commit together or not at all.
     */
    suspend fun applyRoster(cid: String, participants: List<WireParticipant>, users: List<WireUser>) {
        if (participants.isEmpty()) return
        write.transaction {
            val now = clock.nowMillis()
            users.forEach { wire ->
                val u = wire.toLocal()
                db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, if (wire.deleted) 1L else 0L)
            }
            // Foreign keys are off and the roster may land before the metadata delta that
            // created the row — the same reason every other write path stubs first.
            db.conversationQueries.insertStubIfAbsent(cid, GROUP)
            db.participantQueries.deleteByConversationExcept(cid, participants.map { it.userId })
            participants.forEach { wp ->
                val p = wp.toLocal(cid, now)
                db.participantQueries.upsertRosterMember(cid, p.userId, p.role, p.joinedAt)
            }
            db.conversationQueries.setMemberCount(participants.size.toLong(), cid)
        }
    }

    suspend fun staleCursors(limit: Long = STALE_BATCH) = write.write {
        db.conversationQueries.staleCursors(limit).executeAsList()
    }

    suspend fun setSyncedRev(cid: String, rev: Long) = write.write { db.conversationQueries.setSyncedRev(rev, cid) }

    /** Cursor-ahead-of-server repair: clamp DOWN, never up. */
    suspend fun setSyncedRevClamped(cid: String, rev: Long) = write.write { db.conversationQueries.clampSyncedRev(rev, cid) }

    /**
     * The composer's own debounced save.
     *
     * The stamp is minted here, beside the text, and not when the push goes out — the
     * cross-client contract, stated in the columns' declaration and in `web/src/ui/drafts.ts`,
     * which mints it in the same place. The sync bit goes to 0 in the same statement, so a
     * keystroke during a request cannot leave the row claiming a sync the server does not have.
     *
     * No request, no outbox row, no revision, no `sort_at` — unchanged. The PUT is a separate
     * decision on a longer wait ([DraftSync.PUT_QUIET_MS]) made by the screen.
     */
    suspend fun setDraft(cid: String, draft: String?, stillCurrent: () -> Boolean = { true }) = write.write {
        if (stillCurrent()) db.conversationQueries.setDraft(draft, clock.nowMillis(), cid)
        Unit
    }

    /**
     * The conversation whose composer currently holds focus, or null — the half of
     * [DraftSync.decide]'s rule that no column can answer.
     *
     * A dependency of the REPOSITORY rather than of the screen, on [locked]'s precedent and for
     * its reason: the decision that needs it runs inside [applyDelta]'s transaction, which is
     * the sync engine's coroutine and not the composition's. A screen that had to remember to
     * defend its own composer would be a screen the next surface forgets to.
     */
    private val focusedComposer = MutableStateFlow<String?>(null)

    fun composerFocus(cid: String, focused: Boolean) {
        if (focused) focusedComposer.value = cid else focusedComposer.compareAndSet(cid, null)
    }

    /**
     * What the push should carry, read at the moment it is made: the stored text and the stamp
     * minted beside it. Null when there is no stamp at all — a row written before schema v17,
     * or a conversation this device has never typed into — and that is precisely the case that
     * must send nothing rather than invent an instant.
     */
    suspend fun draftToPush(cid: String): DraftSync.Push? = write.write {
        val row = db.conversationQueries.byId(cid).executeAsOneOrNull() ?: return@write null
        row.draft_updated_at?.let { DraftSync.Push(row.draft, it) }
    }

    /**
     * `PUT /conversations/{id}/draft` was accepted, so the server is now known to hold a draft
     * for this row — or known to hold none, when the request carried an empty one, which is why
     * [synced] is an argument rather than a constant.
     *
     * Neither the text nor the stamp is written back: the user may have typed three more words
     * while the request was in flight, and the only field this write owns is the bit it just
     * learned. See the column's declaration in `Conversation.sq`.
     */
    suspend fun markDraftSynced(cid: String, synced: Boolean, pushedAt: Long) = write.write {
        db.conversationQueries.setDraftSynced(if (synced) 1L else 0L, cid, pushedAt)
    }

    /**
     * The per-conversation wallpaper override. Null clears it, returning the conversation to
     * the device's global default and then to no background.
     *
     * One local write and nothing else — no request, no outbox row, no revision, no sequence,
     * no `sort_at`. It is [setDraft]'s twin rather than [setFolder]'s: filing and archiving
     * are per-participant settings the server owns, so both enqueue an op, while a background
     * has no column on any server-side record, no endpoint, no delta field and no frame to
     * enqueue anything to. Nothing another participant can observe changes, and the chat list
     * does not reorder — a background is presentation, not recency.
     */
    suspend fun setWallpaper(cid: String, wallpaperId: String?) = write.write {
        db.conversationQueries.setWallpaper(wallpaperId, cid)
    }

    /** Optimistic local write; the conversation delta reconciles. */
    suspend fun setPinnedLocal(cid: String, me: String, pinned: Boolean) = write.write {
        db.participantQueries.setPinned(if (pinned) 1L else 0L, cid, me)
    }

    suspend fun setMutedLocal(cid: String, me: String, mutedUntil: Long?) = write.write {
        db.participantQueries.setMuted(mutedUntil, cid, me)
    }

    /**
     * The disappearing timer's optimistic mirror write. Verbatim, [setMutedLocal]'s terms: the
     * delta is authoritative for the column and heals any divergence.
     */
    suspend fun setDisappearLocal(cid: String, seconds: Long?) = write.write {
        db.conversationQueries.setDisappearSeconds(seconds, cid)
    }

    /**
     * Files a conversation into a folder, or out of every folder with `folderId = null`.
     * Returns false when nothing was queued.
     *
     * The local write and the queue row commit in one transaction, which is
     * [MessageRepository.react]'s rule for its reason: two transactions would admit a chat list
     * showing the conversation under a tab with no queue entry to ever make that true, or a
     * queue entry for a move the user cannot see.
     */
    suspend fun setFolder(cid: String, folderId: String?): Boolean {
        // TEXT locally (every server id on this client is TEXT), a number on the wire. A value
        // that is not a number is refused here rather than encoded as a string the server's
        // `integer` rule would coerce -- an impossible input, refused loudly-locally rather
        // than silently-remotely.
        val wireId = folderId?.toLongOrNull()
        if (folderId != null && wireId == null) return false
        val payload = SkeinJson.encodeToString(JsonObject.serializer(), folderPayload(wireId))
        val now = clock.nowMillis()

        val queued = write.transaction {
            val row = db.conversationQueries.byId(cid).executeAsOneOrNull() ?: return@transaction false
            if (row.folder_id == folderId) return@transaction false
            db.conversationQueries.setFolderLocal(folderId, cid)
            db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_FOLDER, cid, cid, payload, 0L, now)
            true
        } // ← durable HERE: the tab the conversation moved to and the op that will make it true.

        if (!queued) return false
        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * Archives a conversation or clears the marker. Returns false when nothing was queued.
     *
     * [setFolder]'s shape exactly — same one transaction, same no-op probe, same
     * compare-and-swap on the ack. Archived means `archived_at IS NOT NULL`, so the probe is
     * [isArchived] over the column, and the local instant is `now`, as the server's
     * `SetArchived` writes it.
     */
    suspend fun setArchived(cid: String, archived: Boolean): Boolean {
        val payload = SkeinJson.encodeToString(JsonObject.serializer(), buildJsonObject { put("archived", archived) })
        val now = clock.nowMillis()

        val queued = write.transaction {
            val row = db.conversationQueries.byId(cid).executeAsOneOrNull() ?: return@transaction false
            if (isArchived(row.archived_at) == archived) return@transaction false
            db.conversationQueries.setArchivedLocal(if (archived) now else null, cid)
            db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_ARCHIVED, cid, cid, payload, 0L, now)
            true
        } // ← durable HERE

        if (!queued) return false
        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * Mark as unread, or clear the mark and read to [readTo] (default the chat's `last_seq`).
     * [setArchived]'s shape: the local write and the queue row commit together, and the later
     * mark replaces a queued earlier one, so a mark made offline reaches the server when the
     * network returns and is never replayed after its undo. The no-op probe skips a mark the
     * chat already shows.
     */
    suspend fun setMarked(cid: String, marked: Boolean, readTo: Long? = null): Boolean {
        val now = clock.nowMillis()
        val queued = write.transaction {
            val row = db.conversationQueries.byId(cid).executeAsOneOrNull() ?: return@transaction false
            val seq = readTo ?: row.last_seq
            val unchanged = if (marked) row.marked_unread == 1L else row.marked_unread == 0L && row.local_read_seq >= seq
            if (unchanged) return@transaction false
            if (!marked) db.conversationQueries.setLocalReadSeq(seq, cid)
            db.conversationQueries.setMarkedUnread(if (marked) 1L else 0L, cid)
            val payload = SkeinJson.encodeToString(MarkPayload.serializer(), MarkPayload(marked, if (marked) 0L else seq))
            db.outboxQueries.enqueueOrReplace(OpType.CONV_SET_MARKED, cid, cid, payload, 0L, now)
            true
        } // ← durable HERE

        if (!queued) return false
        scheduler.ensureScheduled()
        wake()
        return true
    }

    suspend fun peerWatermarks(cid: String, me: String) = write.write {
        db.participantQueries.peerWatermarks(cid, me).executeAsOneOrNull()
    }

    fun peerWatermarksFlow(cid: String, me: String) = db.participantQueries.peerWatermarks(cid, me).asFlow().mapToList(Dispatchers.IO)

    fun byIdFlow(cid: String) = db.conversationQueries.byId(cid).asFlow().mapToOneOrNull(Dispatchers.IO)

    /**
     * Every profile this device holds. Unscoped on purpose: a group bubble's author and a
     * system event's actor may both be a departed member, who is in no roster by definition,
     * so a per-conversation query would be exactly wrong for the case the batched `GET
     * /users?ids=` exists to serve.
     */
    fun profilesFlow() = db.userQueries.profiles().asFlow().mapToList(Dispatchers.IO)

    /** The member-list screen's rows: membership joined to names at read time. */
    fun rosterFlow(cid: String) = db.participantQueries.rosterWithNames(cid).asFlow().mapToList(Dispatchers.IO)

    /** The requester's own row, which is what gates the admin-only actions locally. */
    fun myParticipantFlow(cid: String, me: String) = db.participantQueries.mine(cid, me).asFlow().mapToOneOrNull(Dispatchers.IO)

    /**
     * Not `private`: [SearchRepository] runs the same `chatList` statement with the same
     * bound, so the two must not be able to drift into covering different rows.
     */
    companion object {
        const val CHAT_LIST_LIMIT = 500L
        const val STALE_BATCH = 20L

        /**
         * A mute clock never spins faster than this, and re-checks at least this often in case
         * the wall clock was moved.
         */
        const val MIN_TICK_MS = 1_000L
        const val MAX_TICK_MS = 60L * 60L * 1_000L
        const val GROUP = "group"

        fun isArchived(archivedAt: Long?): Boolean = archivedAt != null

        /**
         * `{"folder_id": 7}` or `{"folder_id": null}` — the key is always present, and a
         * `@Serializable` data class could not promise that.
         */
        fun folderPayload(folderId: Long?): JsonObject = buildJsonObject {
            put("folder_id", folderId?.let(::JsonPrimitive) ?: JsonNull)
        }
    }
}
