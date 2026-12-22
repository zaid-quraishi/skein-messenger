package chat.skein.sync

import chat.skein.data.MessageRepository
import chat.skein.data.Preview
import chat.skein.data.SessionStore
import chat.skein.data.Timestamps
import chat.skein.data.TransactionRunner
import chat.skein.data.applySystemEvents
import chat.skein.data.namesUnknownUser
import chat.skein.data.replaceAll
import chat.skein.data.toLocal
import chat.skein.db.SkeinDb
import chat.skein.net.SocketEvent
import chat.skein.platform.Clock
import chat.skein.platform.Notifier

/**
 * Routes every server→client event through the same `upsertFromServer` used by sync. One write
 * path, one merge rule. The socket is not a special case; it is a latency optimisation.
 *
 * The UI never renders from a socket frame: the frame is committed to SQLDelight first and the
 * screen is a projection of SQLDelight.
 */
class EventApplier(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val messages: MessageRepository,
    private val session: SessionStore,
    private val typing: TypingBus,
    private val calls: chat.skein.call.CallBus,
    private val clock: Clock,
    private val syncConversation: suspend (String) -> Unit,
    /**
     * The metadata delta, for first sight of an unknown conversation. Separate from
     * [syncConversation], which fetches messages: a conversation this device has never heard of
     * is missing its type, title, avatar, `member_count` and both `min_*`, and only the
     * metadata delta supplies those.
     */
    private val syncMetadata: suspend () -> Unit = {},
    /** The delivered watermark, advanced after each applied `msg.new`. */
    private val advanceDelivered: suspend (String) -> Unit = {},
    private val onSessionCleared: suspend () -> Unit,
    private val notifier: () -> Notifier,
    private val hooks: SyncHooks = SyncHooks(),
) {
    class SyncHooks(
        /** `SyncEngine.requestMetadataRefresh`: coalesced and jittered. */
        val requestMetadataRefresh: () -> Unit = {},
        /** `SyncEngine.refreshRoster`: a system line named an unknown user. */
        val refreshRoster: suspend (String) -> Unit = {},
        /** `SyncEngine.clearIfRead`. */
        val clearIfRead: suspend (String) -> Unit = {},
    )

    suspend fun apply(event: SocketEvent) {
        when (event) {
            is SocketEvent.MsgNew -> onMsgNew(event)

            is SocketEvent.MsgEdit -> onMsgEdit(event)

            is SocketEvent.MsgDelete -> onMsgDelete(event)

            is SocketEvent.ReadUpdate -> onReadUpdate(event)

            is SocketEvent.DeliveredUpdate -> write.write {
                db.participantQueries.setDelivered(event.seq, Timestamps.parseMillis(event.at), event.conversationId, event.userId)
            }

            is SocketEvent.TicksUpdate -> write.write {
                db.conversationQueries.applyTicks(event.readSeq, event.deliveredSeq, event.conversationId)
            }

            is SocketEvent.ConvChanged -> hooks.requestMetadataRefresh()

            is SocketEvent.ReactionUpdate -> onReactionUpdate(event)

            is SocketEvent.PollUpdate -> onPollUpdate(event)

            is SocketEvent.PinUpdate -> onPinUpdate(event)

            is SocketEvent.Typing -> typing.emit(TypingSignal(event.conversationId, event.userId, event.on, clock.nowMillis()))

            is SocketEvent.CallOffer, is SocketEvent.CallAnswer, is SocketEvent.CallIce, is SocketEvent.CallEnd ->
                calls.emit(event)

            // `endSession()` only for an actual revocation: `conn.close` has a second producer
            // besides `RevokeDevice` (whose reason defaults to `"revoked"`) —
            // `ThrottleClientErrors`, which closes and revokes a live device after 60 4xx
            // responses in a minute.
            is SocketEvent.ConnClose -> {
                if (event.reason == "revoked") session.endSession() else session.clear()
                onSessionCleared()
            }
        }
    }

    /**
     * A `read.update`. A read about ME — from my other devices, or the server's actor credit —
     * also moves myRead forward in the same write, so the chat list's count clears the moment
     * the frame lands.
     */
    private suspend fun onReadUpdate(event: SocketEvent.ReadUpdate) {
        val mine = event.userId == session.peek()?.userId
        write.write {
            db.participantQueries.setRead(event.seq, Timestamps.parseMillis(event.at), event.conversationId, event.userId)
            if (mine) db.conversationQueries.setLocalReadSeq(event.seq, event.conversationId)
        }
        if (mine) hooks.clearIfRead(event.conversationId)
    }

    /**
     * Gap detection: read `maxSeq(cid)` before the write, apply the upsert, and if `m.seq >
     * localMax + 1` a frame was lost, so resync that conversation. A gap is never an error
     * condition and never blocks application of the event.
     *
     * The socket never advances `last_synced_rev`. Because the cursor did not move, the
     * subsequent sync re-fetches the whole range including this message, whose upsert is a
     * no-op — which is what makes lost socket frames self-healing.
     */
    private suspend fun onMsgNew(event: SocketEvent.MsgNew) {
        val localMax = messages.maxSeq(event.conversationId)
        // The envelope's cid is authoritative; the message body does not repeat it.
        val m = event.message.toLocal(event.conversationId)
        val me = session.peek()?.userId
        /*
         * First sight: you are added to a group, a member sends, and the frame beats your next
         * delta poll.
         */
        val before = write.write { db.conversationQueries.byId(m.conversationId).executeAsOneOrNull() }
        val firstSight = before == null

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(m.conversationId, "dm")
            // The attachment rides in the same frame and lands in the same transaction. Absent
            // entirely for text, system and tombstoned rows. So do the reactions — a `msg.new`
            // IS a message row, so the wholesale replace applies here exactly as it does on the
            // sync path, tombstone included. And so does the link preview: a `msg.new` carrying
            // none deletes the local row, which is what makes a tombstone drop its card with no
            // special case. The poll rides the same rule: a `msg.new` IS a message row, so the
            // wholesale replace applies here identically, and one carrying none clears the
            // options and the tallies.
            messages.upsertFromServerInTransaction(
                m,
                event.message.attachment,
                event.message.reactions,
                event.message.linkPreview,
                event.message.poll,
                event.message.mentions,
                event.message.pinned,
                event.message.contact,
                event.message.location,
                event.message.expiresAt,
                event.message.sticker,
            )
            // A membership system message narrows the roster gap between snapshots, inside the
            // same transaction as the message that caused it.
            db.applySystemEvents(m.conversationId, listOf(m), clock.nowMillis())
            val seq = m.seq
            if (seq != null) {
                val attachment = event.message.attachment
                db.conversationQueries.applyNew(
                    seq = seq,
                    // The server's marker, not the body alone: my own voice note's echo wrote
                    // NULL here and emptied the chat-list row.
                    preview = Preview.forMessage(
                        m.type,
                        m.body,
                        attachment?.kind,
                        animated = attachment?.animated == true,
                        borderless = attachment?.borderless == true,
                    ),
                    senderId = m.senderId,
                    at = m.createdAt,
                    rev = m.rev,
                    id = m.conversationId,
                )
                if (me != null && m.senderId == me) {
                    db.conversationQueries.clearMarkIfOwnMessageAdvances(m.conversationId, seq)
                    db.conversationQueries.setLocalReadSeq(seq, m.conversationId)
                }
            }
        }

        val seq = m.seq
        if (seq != null && seq > localMax + 1) syncConversation(event.conversationId)
        // Same shape as the gap repair above — an already-accepted socket-triggered fetch —
        // and non-fatal for the same reason: the periodic delta would get there anyway, this
        // only makes the untitled row correct now rather than at the next poll.
        if (firstSight) syncMetadata()
        if (before?.request == 1L || before?.pending == 1L) hooks.requestMetadataRefresh()
        // A system line naming someone this device has no profile for would read "Someone";
        // the roster response carries the profiles, and the line re-renders from `user`.
        if (m.type == SYSTEM && namesUnknownUser(m.conversationId, m.body)) hooks.refreshRoster(m.conversationId)
        // A null sender is a server-authored system row, and a system message must NOT wake a
        // device or post a notification of its own. `newestUnread` already excludes it, so this
        // only saves the round trip — but stating it here keeps "raises no alert" out of the
        // hands of `null != me` evaluating to true.
        if (me != null && m.senderId != null && m.senderId != me) notifier().postFor(event.conversationId)
        if (me != null && m.senderId == me && seq != null) hooks.clearIfRead(event.conversationId)
        // After the row is committed: the watermark call reads max(seq) from the store, so it
        // must run after the transaction, and it is fire-and-forget like the sync-path call —
        // the server clamps and ignores regressions.
        if (seq != null) advanceDelivered(event.conversationId)
    }

    /** A group system line whose actor or any target has no local `user` row. */
    private suspend fun namesUnknownUser(cid: String, body: String?): Boolean = write.write { db.namesUnknownUser(cid, listOf(body)) }

    private suspend fun onMsgEdit(event: SocketEvent.MsgEdit) = write.transaction {
        db.messageQueries.applyEdit(event.body, Timestamps.parseMillis(event.editedAt), event.rev, event.messageId)
        // An edited caption keeps its media's marker, as `EditMessage.php` writes it.
        val media = db.attachmentQueries.markerForMessage(event.messageId).executeAsOneOrNull()
        db.conversationQueries.applyNew(
            seq = event.seq,
            preview = Preview.forMessage("text", event.body, media?.kind, animated = media?.animated == 1L),
            senderId = null,
            at = null,
            rev = event.rev,
            id = event.conversationId,
        )
    }

    /**
     * A message's reactions changed. Two writes behind one guard, and the guard is the
     * message's own `rev` — there is no per-reaction revision anywhere in this system.
     *
     * `>=` and not `>`. `rev` is unique per conversation and every react allocates a fresh one,
     * so an equal `rev` is provably the identical state and re-applying it is a delete plus N
     * inserts for no change, waking every Flow watching the table.
     */
    private suspend fun onReactionUpdate(event: SocketEvent.ReactionUpdate) = write.transaction {
        val row = db.messageQueries.byServerId(event.messageId).executeAsOneOrNull() ?: return@transaction
        if ((row.rev ?: 0L) >= event.rev) return@transaction
        db.reactionQueries.replaceAll(row.local_id, event.reactions, event.rev)
        db.messageQueries.bumpRev(event.rev, row.local_id)
    }

    /**
     * [onReactionUpdate]'s body with the poll's two tables in place of the one.
     *
     * The `>=` guard is the stale-frame rule: a frame carrying a `rev` this device has already
     * passed is discarded whole rather than merged, so a frame arriving out of order behind a
     * newer sync cannot roll a tally backwards.
     */
    private suspend fun onPollUpdate(event: SocketEvent.PollUpdate) = write.transaction {
        val row = db.messageQueries.byServerId(event.messageId).executeAsOneOrNull() ?: return@transaction
        if ((row.rev ?: 0L) >= event.rev) return@transaction
        db.pollQueries.replaceAll(row.local_id, event.poll, event.rev)
        db.messageQueries.bumpRev(event.rev, row.local_id)
    }

    /**
     * [onPollUpdate]'s body with the pin's one row — a null [SocketEvent.PinUpdate.pin] IS the
     * unpin.
     */
    private suspend fun onPinUpdate(event: SocketEvent.PinUpdate) = write.transaction {
        val row = db.messageQueries.byServerId(event.messageId).executeAsOneOrNull() ?: return@transaction
        if ((row.rev ?: 0L) >= event.rev) return@transaction
        db.pinQueries.replaceAll(row.local_id, row.conversation_id, event.pin, event.rev)
        db.messageQueries.bumpRev(event.rev, row.local_id)
    }

    private suspend fun onMsgDelete(event: SocketEvent.MsgDelete) = write.transaction {
        db.messageQueries.applyDelete(Timestamps.parseMillis(event.deletedAt), event.rev, event.messageId)
        db.reactionQueries.deleteForMessage(event.messageId)
        // The poll's two tables on the same terms and for the same reason: a `msg.delete`
        // frame is not a message row, so there is no poll to replace with, and a tombstoned
        // poll must not keep its options or its tallies.
        db.pollQueries.deleteForMessage(event.messageId)
        db.pollQueries.deleteVotesForMessage(event.messageId)
        db.mentionQueries.deleteForMessage(event.messageId)
        db.pinQueries.deleteForMessage(event.messageId)
        db.cardQueries.deleteContactForMessage(event.messageId)
        db.cardQueries.deleteLocationForMessage(event.messageId)
        db.expiryQueries.deleteForMessage(event.messageId)
        db.stickerQueries.deleteRefForMessage(event.messageId)
        db.conversationQueries.applyNew(
            seq = event.seq,
            preview = DELETED_MARKER,
            senderId = null,
            at = null,
            rev = event.rev,
            id = event.conversationId,
        )
    }

    private companion object {
        const val SYSTEM = "system"

        /** `U+0001`-prefixed, so it can never collide with real user text. */
        const val DELETED_MARKER = "deleted"
    }
}
