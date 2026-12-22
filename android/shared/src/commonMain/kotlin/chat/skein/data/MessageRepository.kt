package chat.skein.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import chat.skein.ClientLog
import chat.skein.db.Attachment
import chat.skein.db.Message
import chat.skein.db.MessagePage
import chat.skein.db.PinnedBar
import chat.skein.db.PollPage
import chat.skein.db.PollVotePage
import chat.skein.db.ReactionPage
import chat.skein.db.ScheduledStrip
import chat.skein.db.SkeinDb
import chat.skein.db.ThreadPage
import chat.skein.debug.HaltPoints
import chat.skein.net.AttachmentMeta
import chat.skein.net.DerivePayload
import chat.skein.net.EditPayload
import chat.skein.net.OpType
import chat.skein.net.PinPayload
import chat.skein.net.ReactPayload
import chat.skein.net.SendContactPayload
import chat.skein.net.SendLocationPayload
import chat.skein.net.SendPayload
import chat.skein.net.SendPollPayload
import chat.skein.net.SendStickerPayload
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinJson
import chat.skein.net.UploadPayload
import chat.skein.net.VotePayload
import chat.skein.net.WireAttachment
import chat.skein.net.WireContact
import chat.skein.net.WireLinkPreview
import chat.skein.net.WireLocation
import chat.skein.net.WireMessage
import chat.skein.net.WirePin
import chat.skein.net.WirePoll
import chat.skein.net.WireReaction
import chat.skein.net.WireSticker
import chat.skein.platform.Clock
import chat.skein.platform.OutboxScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlin.uuid.Uuid

class MessageRepository(
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val session: SessionStore,
    /**
     * Read-only, and for exactly one caller: [refreshScheduled]. Nothing else here talks to
     * the network — every *write* goes through the outbox, which is the retry, and this is a
     * read whose caller already has something correct on screen when it fails. (The second
     * such read, the Starred screen's reconcile, left with [StarRepository].)
     */
    private val api: SkeinApi,
    private val clock: Clock,
    private val scheduler: OutboxScheduler,
    private val wake: () -> Unit,
) {
    /**
     * Composes and durably queues one message, returning its `client_id`.
     *
     * `client_id` is minted at the instant the user taps send — not at composer focus, not on
     * the network thread, not on a background dispatcher. Uniqueness is global per sender and
     * never scoped to a conversation, because the server deduplicates on `(sender_id,
     * client_id)` alone: a value reused across conversations makes the second message vanish
     * into the first's acknowledgement. A draft carries no pre-minted identifier, so composing,
     * sending, composing again and sending again produces two different values.
     */
    suspend fun send(conversationId: String, body: String, parent: String? = null): String {
        // The line as the composer held it, which is what its stored draft holds.
        val typed = body
        val body = body.trim()
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = "text", body = body, parentMessageId = parent),
        )

        write.transaction {
            // Foreign keys are off and this conversation may be brand new.
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            // [parent] lands on the PENDING row, which is what makes the quote render in the
            // frame the user tapped Send: the quote joins on the PARENT'S `server_id`, and that
            // is known even though this reply's is not.
            db.messageQueries.insertPending(clientId, conversationId, senderId, parent, body, now)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.outboxQueries.enqueue(
                op = OpType.MSG_SEND,
                clientId = clientId,
                cid = conversationId,
                payload = payload,
                nextAttemptAt = 0L,
                createdAt = now,
            )
            db.conversationQueries.bumpLocalPending(now, Preview.of(body), senderId, conversationId)
            // Sending the draft's words consumes the draft, in the same write: a stored copy of
            // a sent line was waiting to be seeded back.
            db.conversationQueries.consumeDraft(now, conversationId, typed)
        } // ← durable HERE
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)

        // Only after the commit. Neither may run before it.
        scheduler.ensureScheduled() // reboot survival
        wake() // in-process drain
        return clientId
    }

    /** Composes and durably parks one scheduled message, returning its `client_id`. */
    suspend fun schedule(conversationId: String, body: String, parent: String? = null, scheduledAt: Long): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot schedule without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(
                type = "text",
                body = body,
                parentMessageId = parent,
                scheduledAt = Timestamps.formatIso(scheduledAt),
            ),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingScheduled(clientId, conversationId, senderId, parent, body, now, scheduledAt)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            // Deliberately no `bumpLocalPending` — see this function's doc comment.
        } // ← durable HERE: the strip entry and the op that will make it real.

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)

        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    fun scheduledStripFlow(cid: String): Flow<List<ScheduledStrip>> =
        db.messageQueries.scheduledStrip(cid).asFlow().mapToList(Dispatchers.IO)

    /**
     * Populates the strip on a device that does not hold the parks — a fresh install, or a
     * second handset that was not the composing one.
     */
    suspend fun refreshScheduled(cid: String) {
        val senderId = session.peek()?.userId ?: return
        val rows = api.scheduledMessages(cid)
        if (rows.isEmpty()) return
        val now = clock.nowMillis()
        write.transaction {
            rows.forEach { row ->
                val at = Timestamps.parseMillis(row.scheduledAt) ?: return@forEach
                if (db.messageQueries.byLocalId(row.clientId).executeAsOneOrNull() != null) return@forEach
                db.messageQueries.insertPendingScheduled(row.clientId, cid, senderId, row.parentMessageId, row.body, now, at)
            }
        }
    }

    /**
     * Composes and durably queues one media or voice message, returning its `client_id`.
     * Mirrors [send] line for line, and every rule [send]'s doc comment states applies here
     * unchanged — including that the `client_id` is minted at the instant the user taps send.
     */
    suspend fun sendMedia(
        conversationId: String,
        staged: StagedMedia,
        caption: String? = null,
        parent: String? = null,
        albumId: String? = null,
    ): String {
        val clientId = Uuid.random().toString()
        val uploadKey = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val type = AttachmentKind.messageType(staged.kind)
        require(!(type == MessageType.VOICE && !caption.isNullOrEmpty())) { "a voice message cannot carry a caption" }
        val now = clock.nowMillis()

        val uploadPayload = SkeinJson.encodeToString(
            UploadPayload.serializer(),
            UploadPayload(
                path = staged.path,
                thumbPath = staged.thumbPath,
                meta = AttachmentMeta(
                    uploadKey = uploadKey,
                    kind = staged.kind,
                    width = staged.width,
                    height = staged.height,
                    durationMs = staged.durationMs,
                    blurhash = staged.blurhash,
                    original = staged.original,
                    filename = staged.filename,
                    borderless = staged.borderless,
                ),
            ),
        )
        // No `attachment_id` yet — the upload's own commit writes it into this payload through
        // `updatePayload`, which is why nothing joins at drain time.
        val sendPayload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = type, body = caption, parentMessageId = parent, albumId = albumId),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(clientId, conversationId, senderId, parent, type, caption, now)
            albumId?.let { db.messageQueries.setAlbumId(it, clientId) }
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.attachmentQueries.insertLocal(
                localId = clientId,
                kind = staged.kind,
                mime = staged.mime,
                size = staged.size,
                width = staged.width,
                height = staged.height,
                durationMs = staged.durationMs,
                blurhash = staged.blurhash,
                localPath = staged.path,
                thumbPath = staged.thumbPath,
                animated = if (staged.animated) 1L else 0L,
                borderless = if (staged.borderless) 1L else 0L,
            )
            db.outboxQueries.enqueue(OpType.ATT_UPLOAD, clientId, conversationId, uploadPayload, 0L, now)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, sendPayload, 0L, now)
            db.conversationQueries.bumpLocalPending(
                now,
                Preview.marker(staged.kind, caption, animated = staged.animated, borderless = staged.borderless),
                senderId,
                conversationId,
            )
        } // ← durable HERE. Both queue rows, in order, in one commit.
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.ATT_UPLOAD)

        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * Forwards one message into up to five conversations, returning the `client_id` of each
     * message composed. Nothing is returned for a message that is not forwardable, and nothing
     * is written for one either.
     *
     * Not one operation with three destinations — three sends, each with its own `client_id`,
     * its own outbox rows, its own transaction and its own commit. Each is independently
     * retryable, independently failable, and lands or does not land on its own.
     */
    suspend fun forward(sourceLocalId: String, destinations: List<String>): List<String> {
        if (destinations.isEmpty()) return emptyList()
        val source = write.write { db.messageQueries.byLocalId(sourceLocalId).executeAsOneOrNull() } ?: return emptyList()
        if (source.seq == null || source.deleted_at != null) return emptyList()

        return when (source.type) {
            MessageType.TEXT -> destinations.map { send(it, source.body.orEmpty()) }

            MessageType.MEDIA, MessageType.VOICE -> {
                val attachment = write.write { db.attachmentQueries.byLocalId(sourceLocalId).executeAsOneOrNull() }
                // No server id means no handle on the bytes: this device's own photograph,
                // still uploading. Refused rather than degraded to a caption-only text send,
                // which would silently turn somebody's photograph into a sentence.
                val sourceAttachmentId = attachment?.server_id ?: return emptyList()
                destinations.map { forwardMedia(it, source, attachment, sourceAttachmentId) }
            }

            // A sticker forwards as itself: the reference IS the content, the destination send
            // is the ordinary compose, and the mirror gate inside [sendSticker] cannot refuse
            // here — the reference came from a rendered bubble, whose sidecar row is read
            // directly rather than through the catalog (a sticker received from a pack this
            // device never opened must still forward).
            MessageType.STICKER -> {
                val ref = write.write { db.stickerQueries.refByLocalId(sourceLocalId).executeAsOneOrNull() }
                    ?: return emptyList()
                destinations.mapNotNull { forwardSticker(it, ref) }
            }

            MessageType.CONTACT -> {
                val card = write.write { db.cardQueries.contactByLocalId(sourceLocalId).executeAsOneOrNull() }
                    ?: return emptyList()
                destinations.map { sendContact(it, card.user_id, card.username, card.display_name) }
            }

            MessageType.LOCATION -> {
                val spot = write.write { db.cardQueries.locationByLocalId(sourceLocalId).executeAsOneOrNull() }
                    ?: return emptyList()
                destinations.map { sendLocation(it, spot.lat, spot.lng, spot.label) }
            }

            // `system`, `poll` (a tally is a conversation's own fact, not a copyable one), and
            // anything a future server type introduces. Not forwardable.
            else -> emptyList()
        }
    }

    /**
     * One destination's sticker forward: [sendSticker]'s transaction with the reference and
     * dimensions taken from the SOURCE sidecar rather than the catalog mirror.
     */
    private suspend fun forwardSticker(conversationId: String, ref: chat.skein.db.Sticker_ref): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = MessageType.STICKER, sticker = SendStickerPayload(ref.sticker_id)),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(
                localId = clientId,
                cid = conversationId,
                senderId = senderId,
                parent = null,
                type = MessageType.STICKER,
                body = null,
                now = now,
            )
            db.stickerQueries.insertRefLocal(clientId, ref.sticker_id, ref.width, ref.height, ref.emoji, ref.animated)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            db.conversationQueries.bumpLocalPending(now, Preview.of("Sticker"), senderId, conversationId)
        } // ← durable HERE

        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)
        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * One media forward into one conversation — [sendMedia]'s transaction with two
     * substitutions and nothing else new.
     *
     * `att.derive` replaces `att.upload`, and the rows are enqueued in one transaction, derive
     * first. The derive's AUTOINCREMENT `outbox.id` is therefore strictly lower, so `dueHeads`'
     * strict per-conversation FIFO returns them in that order with no ordering rule of their
     * own — the same reason `att.upload` needs none. The derive's ack writes the returned
     * attachment id into this send's payload through `Outbox.sq::updatePayload`, so the send
     * reads one payload and joins nothing at drain time.
     */
    private suspend fun forwardMedia(
        conversationId: String,
        source: Message,
        attachment: Attachment,
        sourceAttachmentId: String,
        caption: String? = source.body?.takeIf { source.type != MessageType.VOICE },
        parent: String? = null,
    ): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot forward without a session" }
        val now = clock.nowMillis()

        val derivePayload = SkeinJson.encodeToString(DerivePayload.serializer(), DerivePayload(sourceAttachmentId))
        // No `attachment_id` yet — the derive's own commit writes it in through
        // `updatePayload`, exactly as the upload's does, which is why nothing joins at drain
        // time.
        val sendPayload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = source.type, body = caption, parentMessageId = parent),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(clientId, conversationId, senderId, parent, source.type, caption, now)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.attachmentQueries.insertLocal(
                localId = clientId,
                kind = attachment.kind,
                mime = attachment.mime,
                size = attachment.size,
                width = attachment.width,
                height = attachment.height,
                durationMs = attachment.duration_ms,
                blurhash = attachment.blurhash,
                localPath = attachment.local_path,
                thumbPath = attachment.thumb_path,
                animated = attachment.animated,
                borderless = attachment.borderless,
            )
            db.outboxQueries.enqueue(OpType.ATT_DERIVE, clientId, conversationId, derivePayload, 0L, now)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, sendPayload, 0L, now)
            db.conversationQueries.bumpLocalPending(
                now,
                Preview.marker(attachment.kind, caption, animated = attachment.animated == 1L, borderless = attachment.borderless == 1L),
                senderId,
                conversationId,
            )
        } // ← durable HERE. Both queue rows, in order, in one commit.
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.ATT_DERIVE)

        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * The one merge rule. Handles the ack of my own pending row, first sight from the socket,
     * and redelivery of the same row by a sync batch. Idempotent: applying the same batch
     * twice leaves the store byte-identical to applying it once.
     *
     * Not a transaction of its own — callers wrap batches so a 200-row sync batch produces one
     * Flow emission rather than 200.
     */
    fun upsertFromServerInTransaction(
        m: LocalMessage,
        attachment: WireAttachment? = null,
        reactions: List<WireReaction>? = null,
        linkPreview: WireLinkPreview? = null,
        poll: WirePoll? = null,
        mentions: List<String>? = null,
        pinned: WirePin? = null,
        contact: WireContact? = null,
        location: WireLocation? = null,
        expiresAt: String? = null,
        sticker: WireSticker? = null,
    ) {
        db.conversationQueries.insertStubIfAbsent(m.conversationId, "dm")
        /*
         * The attachment is a SIBLING row, not a field on the message. That is why
         * [LocalMessage] gains nothing and `messageQueries.upsertFromServer`'s named-argument
         * call sites are untouched: one extra call here covers all three inbound paths — the
         * sync batch's single transaction, the socket applier's, and `applyAck`'s — because all
         * three already funnel through this function, inside their own transaction. A message
         * and its attachment therefore commit together or not at all, and there is no window in
         * which a media bubble exists with nothing to render.
         */
        attachment?.let { db.attachmentQueries.upsertFromServer(it, m.localId) }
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
            // `local_created_at` is only used on INSERT; the UPSERT deliberately leaves an
            // existing row's value alone so the user's scroll position cannot shift.
            localCreatedAt = m.createdAt ?: clock.nowMillis(),
            editedAt = m.editedAt,
            deletedAt = m.deletedAt,
        )
        // The album the row was sent in, from every server row that names one.
        m.albumId?.let { db.messageQueries.setAlbumId(it, m.localId) }
        db.reactionQueries.replaceAll(m.localId, reactions.orEmpty(), m.rev)
        /*
         * The fourth sibling, applied inside the transaction that writes its message row and
         * after the upsert — `reactions`' position and `reactions`' reason, not the
         * attachment's.
         */
        if (linkPreview == null) {
            db.linkPreviewQueries.deletePreview(m.localId, m.rev)
        } else {
            db.linkPreviewQueries.upsertPreview(
                localId = m.localId,
                url = linkPreview.url,
                title = linkPreview.title,
                description = linkPreview.description,
                imageUrl = linkPreview.image,
                rev = m.rev,
            )
        }
        /*
         * The FIFTH sibling, in `reactions`' position and for `reactions`' reason: its
         * statements are rev-gated against the rev the upsert has ALREADY settled, so they need
         * the row to exist by the time they run.
         */
        db.pollQueries.replaceAll(m.localId, poll, m.rev)
        /*
         * The SIXTH sibling, same position, same gate, same authoritative-absence rule: an
         * edit's re-resolution arrives as a new row state whose list replaces this one
         * wholesale, and a tombstone empties it with no branch.
         */
        db.mentionQueries.replaceAll(m.localId, mentions.orEmpty(), m.rev)
        // The SEVENTH sibling: one row or none, same gate, same absence rule.
        db.pinQueries.replaceAll(m.localId, m.conversationId, pinned, m.rev)
        // The EIGHTH and NINTH: the card and the location.
        db.cardQueries.replaceContact(m.localId, contact, m.rev)
        /* The tombstone for a subject this device has never otherwise seen. */
        if (contact?.deleted == true) {
            db.userQueries.upsertUser(contact.userId, "", "", null, null, 1L)
        }
        db.cardQueries.replaceLocation(m.localId, location, m.rev)
        // The TENTH: the expiry stamp, same gate, same absence rule.
        db.expiryQueries.replaceExpiry(m.localId, expiresAt, m.rev)
        // The ELEVENTH: the sticker reference, same gate, same absence rule.
        db.stickerQueries.replaceSticker(m.localId, sticker, m.rev)
    }

    suspend fun applyServerMessages(cid: String, messages: List<WireMessage>) = write.transaction {
        messages.forEach {
            if (it.seq != null && Timestamps.parseMillis(it.createdAt) == null) {
                ClientLog.sink(
                    "SkeinSync",
                    "null_created_at server_id=${it.id} seq=${it.seq} raw=${it.createdAt ?: "<absent>"}",
                )
            }
            upsertFromServerInTransaction(
                it.toLocal(cid),
                it.attachment,
                it.reactions,
                it.linkPreview,
                it.poll,
                it.mentions,
                it.pinned,
                it.contact,
                it.location,
                it.expiresAt,
                it.sticker,
            )
        }
    }

    /**
     * The conversation's page.
     *
     * [ceiling] is jump-to-message: the highest `seq` the window may contain, with pending
     * rows collapsing to the same sentinel they sort by. [NO_CEILING] is the ordinary mode and
     * is what every caller but a jump passes — the window is then simply the newest [limit]
     * rows, exactly as before the parameter existed.
     */
    fun pageFlow(cid: String, limit: Long, ceiling: Long = NO_CEILING): Flow<List<MessagePage>> =
        db.messageQueries.messagePage(cid, ceiling, limit).asFlow().mapToList(Dispatchers.IO)

    /**
     * The chips for the same window [pageFlow] renders — a second Flow, combined with the first
     * in the ViewModel rather than joined into it, because a `GROUP BY` join would multiply
     * `messagePage`'s cardinality and a `group_concat` subquery is the per-row shape that query
     * forbids.
     *
     * [limit] and [ceiling] must be the same values passed to [pageFlow]: `reactionPage`'s
     * window subquery repeats that query's `ORDER BY` textually and now its ceiling clause too,
     * so both windows are the same rows. A jumped view whose chips came from a different window
     * would show reactions on the wrong bubbles.
     */
    fun reactionsFlow(cid: String, limit: Long, me: String, ceiling: Long = NO_CEILING): Flow<List<ReactionPage>> =
        db.reactionQueries.reactionPage(me, cid, ceiling, limit).asFlow().mapToList(Dispatchers.IO)

    fun pollOptionsFlow(cid: String, limit: Long, ceiling: Long = NO_CEILING): Flow<List<PollPage>> =
        db.pollQueries.pollPage(cid, ceiling, limit).asFlow().mapToList(Dispatchers.IO)

    /** The tallies for the same window, counted and self-marked in SQL. */
    fun pollVotesFlow(cid: String, limit: Long, me: String, ceiling: Long = NO_CEILING): Flow<List<PollVotePage>> =
        db.pollQueries.pollVotePage(me, cid, ceiling, limit).asFlow().mapToList(Dispatchers.IO)

    /**
     * The `seq` of a message named by its server id, or null while this device does not hold
     * it.
     */
    suspend fun seqOfServerId(serverId: String): Long? = write.write {
        db.messageQueries.byServerId(serverId).executeAsOneOrNull()?.seq
    }

    /**
     * A GIF from the emoji panel: [forwardMedia]'s derive, so no byte is copied, but with no
     * body (a source's caption is never copied into another chat) and with the composer's
     * reply [parent] (a pick carries the reply target, the rich-input rule). Null, and nothing
     * written, for a source that is not an acknowledged, live attachment.
     */
    suspend fun sendDerived(conversationId: String, sourceLocalId: String, parent: String?): String? {
        val source = write.write { db.messageQueries.byLocalId(sourceLocalId).executeAsOneOrNull() } ?: return null
        if (source.seq == null || source.deleted_at != null) return null
        val attachment = write.write { db.attachmentQueries.byLocalId(sourceLocalId).executeAsOneOrNull() } ?: return null
        val sourceAttachmentId = attachment.server_id ?: return null
        return forwardMedia(conversationId, source, attachment, sourceAttachmentId, caption = null, parent = parent)
    }

    /** Every reaction on one message, by person. */
    fun reactionsFlow(localId: String): Flow<List<chat.skein.db.Reaction>> =
        db.reactionQueries.forMessage(localId).asFlow().mapToList(Dispatchers.IO)

    /** The thread screen's page: [root] plus its direct replies, ascending. */
    fun threadFlow(cid: String, root: String): Flow<List<ThreadPage>> =
        db.messageQueries.threadPage(cid, root).asFlow().mapToList(Dispatchers.IO)

    suspend fun maxSeq(cid: String): Long = write.write {
        db.messageQueries.maxSeq(cid).executeAsOneOrNull()?.max_seq ?: 0L
    }

    suspend fun firstUnreadSeq(cid: String): Long? = write.write {
        db.messageQueries.firstUnreadSeq(cid).executeAsOneOrNull()?.first_unread_seq
    }

    suspend fun newestUnread(cid: String, me: String, limit: Long = 5) = write.write {
        db.messageQueries.newestUnread(cid, me, limit).executeAsList()
    }

    suspend fun byLocalId(localId: String) = write.write { db.messageQueries.byLocalId(localId).executeAsOneOrNull() }

    /**
     * Deleting a never-acknowledged message: the outbox entry and the local row go, with no
     * server call — no server-side identifier exists. If the server had in fact stored it, it
     * reappears through ordinary sync as an acknowledged message the user can then delete
     * normally: convergence rather than silent divergence.
     */
    suspend fun deleteUnacknowledged(localId: String): Boolean = write.transaction {
        val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
        if (row.seq != null) return@transaction false
        db.outboxQueries.deleteByClientId(localId)
        db.messageQueries.deleteLocal(localId)
        // The attachment row goes with it, and taking it in the same transaction is what lets
        // the boot sweep reclaim the staged bytes: the sweep deletes files no row claims, so a
        // row left behind here would pin a 25 MB video in a directory the OS never reclaims,
        // for a message the user has already discarded.
        db.attachmentQueries.deleteLocal(localId)
        true
    }

    /**
     * Edit, whichever side of the acknowledgement the message is on.
     *
     * Once a body has been accepted, never try to deliver an edit by resending the same
     * `client_id` — the server applies first-write-wins and would return the original ack with
     * the stored body unchanged. Publish a `msg.edit` against the assigned `message_id`
     * instead, which is also when the edited marker becomes correct.
     */
    suspend fun edit(localId: String, body: String) {
        if (editUnacknowledged(localId, body)) return
        queueOp(localId, OpType.MSG_EDIT, SkeinJson.encodeToString(EditPayload.serializer(), EditPayload(body)))
    }

    /**
     * Delete, whichever side of the acknowledgement the message is on. If an attempt for a
     * still-queued message is in flight and the server accepts it, the row is hidden from the
     * sender immediately and an ordinary delete is issued once the acknowledgement supplies
     * the `message_id` — strict FIFO per conversation guarantees the `msg.send` row drains
     * before the `msg.delete` row becomes the head.
     */
    suspend fun delete(localId: String) {
        if (deleteUnacknowledged(localId)) return
        val row = write.write { db.messageQueries.byLocalId(localId).executeAsOneOrNull() } ?: return
        write.transaction {
            db.messageQueries.markDeletedLocally(clock.nowMillis(), localId)
            db.reactionQueries.deleteForMessage(localId)
            // Replacing, for queueOp's reason: a delete after a refused one is not a crash.
            db.outboxQueries.enqueueOrReplace(OpType.MSG_DELETE, localId, row.conversation_id, "{}", 0L, clock.nowMillis())
        }
        scheduler.ensureScheduled()
        wake()
    }

    /**
     * Cancels a scheduled message. Returns false when the row is not a parked schedule and
     * nothing was written.
     */
    suspend fun cancelScheduled(localId: String): Boolean {
        val now = clock.nowMillis()

        // `null` is the refusal, `false` a purely local cancel, `true` one that needs the
        // network -- three outcomes rather than two, so "nothing was a parked schedule" and
        // "the park never left the device" are not reported by the same value.
        val enqueued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction null
            // Parked, and nothing else: a row with a `seq` is already in the flow and a row
            // with no `scheduled_at` is an ordinary pending send, which has its own
            // affordance.
            if (row.seq != null || row.scheduled_at == null) return@transaction null

            val park = db.outboxQueries.byClientIdAndOp(localId, OpType.MSG_SEND).executeAsOneOrNull()
            if (park == null) {
                db.outboxQueries.enqueueOrReplace(OpType.SCHED_CANCEL, localId, row.conversation_id, "{}", 0L, now)
            } else {
                // No `op` filter needed and none wanted: the only rows this message can own
                // are its own park and, for a scheduled media send it cannot yet have, its
                // upload.
                db.outboxQueries.deleteByClientId(localId)
            }
            db.messageQueries.deleteLocal(localId)
            park == null
        } ?: return false // ← durable HERE: the strip entry is gone, and its cancel with it.

        // Only the branch that queued something needs a drain. The local branch transmitted
        // nothing and has nothing to transmit -- waking for it would be a pass over an empty
        // queue on the commonest cancel there is.
        if (enqueued) {
            scheduler.ensureScheduled()
            wake()
        }
        return true
    }

    /**
     * Set ([emoji] non-null) or clear ([emoji] null) this user's reaction on one message — a
     * desired end state, never a toggle.
     *
     * One transaction, for the reason [send] gives for its own: two would admit a rendered chip
     * with no queue entry (a reaction that looks applied and never will be) or a queue entry
     * with no chip. The local row is written optimistically alongside the outbox row and the
     * commit is the durability point; [scheduler] and [wake] run only after it. Returns false
     * when nothing was queued.
     */
    suspend fun react(localId: String, emoji: String?): Boolean {
        val me = session.peek()?.userId ?: return false
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(ReactPayload.serializer(), ReactPayload(emoji))

        val queued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
            if (row.server_id == null || row.deleted_at != null) return@transaction false
            // Optimistic, and in the SAME transaction as the queue row. `upsertOne` replaces
            // rather than accumulates — the one-per-user rule is the primary key's job.
            if (emoji == null) db.reactionQueries.deleteOne(localId, me) else db.reactionQueries.upsertOne(localId, me, emoji)
            db.outboxQueries.enqueueOrReplace(OpType.MSG_REACT, localId, row.conversation_id, payload, 0L, now)
            true
        } // ← durable HERE: the chip and the queue entry commit together or not at all.

        if (!queued) return false

        /*
         * The same `outbox_committed` point [send] arms, at the same place in the same order:
         * after the commit, before the scheduler and before any network attempt.
         */
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * Composes and durably queues a poll — [send]'s transaction with a different `type` and one
     * extra payload field, and nothing else.
     */
    suspend fun sendPoll(conversationId: String, question: String, options: List<String>, multi: Boolean, parent: String? = null): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = MessageType.POLL, body = question, parentMessageId = parent, poll = SendPollPayload(options, multi)),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(
                localId = clientId,
                cid = conversationId,
                senderId = senderId,
                // The reply the composer holds, as a sticker carries it.
                parent = parent,
                type = MessageType.POLL,
                body = question,
                now = now,
            )
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            options.forEachIndexed { index, label ->
                db.pollQueries.insertOptionLocal(clientId, index.toLong(), label, if (multi) 1L else 0L, 0L)
            }
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            db.conversationQueries.bumpLocalPending(now, Preview.of(question), senderId, conversationId)
        } // ← durable HERE
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)
        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * Casts, changes or retracts this device's user's vote — [star]'s shape with a set in place
     * of a boolean.
     *
     * [options] is the voter's whole desired set, and an empty list is a legitimate value: it
     * is a retraction. That is what makes the queue row safely replayable and what lets the op
     * coalesce on the message — vote, change, retract while offline collapse to the last
     * intent, and the intermediate states never reach the server.
     */
    suspend fun vote(localId: String, options: List<Int>): Boolean {
        val now = clock.nowMillis()
        val me = session.peek()?.userId ?: return false
        val payload = SkeinJson.encodeToString(VotePayload.serializer(), VotePayload(options))

        val queued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
            if (row.server_id == null || row.deleted_at != null) return@transaction false

            db.pollQueries.replaceMine(localId, me)
            options.forEach { db.pollQueries.insertMine(localId, me, it.toLong()) }
            db.outboxQueries.enqueueOrReplace(OpType.MSG_VOTE, localId, row.conversation_id, payload, 0L, now)
            true
        } // ← durable HERE: the bar and the queue entry commit together or not at all.

        if (!queued) return false

        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)
        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * Close this device's user's own poll — [vote]'s shape with an empty payload, because the
     * route takes no body and the server's one-way door (`WHERE closed_at IS NULL`) makes a
     * replay idempotent with nothing carried.
     *
     * Authorship is not tested here. The server folds "not yours to close" into the same 404 a
     * stranger's poll gets, and the UI only offers the entry on [Bubble.mine] — a third copy
     * of the rule in this repository would be one more place for it to drift.
     */
    suspend fun closePoll(localId: String): Boolean {
        val now = clock.nowMillis()
        val queued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
            if (row.server_id == null || row.deleted_at != null) return@transaction false

            db.pollQueries.setClosed(localId)
            db.outboxQueries.enqueueOrReplace(OpType.MSG_POLL_CLOSE, localId, row.conversation_id, "{}", 0L, now)
            true
        } // ← durable HERE: the closed state and the queue entry commit together or not at all.

        if (!queued) return false

        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)
        scheduler.ensureScheduled()
        wake()
        return true
    }

    /**
     * Pin or unpin — [star]'s shape for the shared mark: one transaction, the optimistic row
     * and the queue entry committing together, coalescing on the message. The group admin gate
     * is the server's; the UI withholds the entry from non-admins, and a raced demotion answers
     * 404, which parks the row.
     */
    suspend fun pin(localId: String, pinned: Boolean): Boolean {
        val now = clock.nowMillis()
        val me = session.peek()?.userId ?: return false
        val payload = SkeinJson.encodeToString(PinPayload.serializer(), PinPayload(pinned))

        val queued = write.transaction {
            val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
            if (row.server_id == null || row.deleted_at != null) return@transaction false

            // Optimistic and rev-less: `upsertIfCurrent`'s gate passes on a NULL comparison
            // only via the dedicated statements, so the direct write pair is used here.
            if (pinned) {
                db.pinQueries.upsertIfCurrent(localId, row.conversation_id, me, now, row.rev ?: 0L)
            } else {
                db.pinQueries.deleteIfCurrent(localId, row.rev ?: 0L)
            }
            db.outboxQueries.enqueueOrReplace(OpType.MSG_PIN, localId, row.conversation_id, payload, 0L, now)
            true
        } // ← durable HERE

        if (!queued) return false

        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)
        scheduler.ensureScheduled()
        wake()
        return true
    }

    /** The pin bar's row, or null — one derived row, `Pin.sq`'s query. */
    fun pinBarFlow(cid: String): Flow<List<PinnedBar>> = db.pinQueries.pinnedBar(cid).asFlow().mapToList(Dispatchers.IO)

    /** The pinned local ids of one conversation, for the menu's Pin/Unpin label. */
    fun pinnedIdsFlow(cid: String): Flow<List<String>> = db.pinQueries.pinnedIds(cid).asFlow().mapToList(Dispatchers.IO)

    /**
     * Send a contact card — [sendPoll]'s transaction with the card row in place of the
     * options. [username]/[displayName] seed the optimistic card from the local `user` row the
     * picker chose from; the server's live-resolved copy replaces them on acknowledgement.
     */
    suspend fun sendContact(
        conversationId: String,
        userId: String,
        username: String?,
        displayName: String?,
        parent: String? = null,
    ): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = MessageType.CONTACT, parentMessageId = parent, contact = SendContactPayload(userId)),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(
                localId = clientId,
                cid = conversationId,
                senderId = senderId,
                // The reply the composer holds.
                parent = parent,
                type = MessageType.CONTACT,
                body = null,
                now = now,
            )
            db.cardQueries.insertContactLocal(clientId, userId, username, displayName, null)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            db.conversationQueries.bumpLocalPending(now, Preview.of(displayName ?: username ?: "Contact"), senderId, conversationId)
        } // ← durable HERE
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)
        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * Send a sticker — the same transaction a fourth time. The dimensions come from the CATALOG
     * MIRROR at compose (the picker only offers stickers the mirror holds), so the sender's own
     * bubble is sized before any acknowledgement, and the wire's rev-gated replace reconciles
     * as ever.
     */
    suspend fun sendSticker(conversationId: String, stickerId: String, parent: String? = null): String? {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = MessageType.STICKER, parentMessageId = parent, sticker = SendStickerPayload(stickerId)),
        )

        val queued = write.transaction {
            val sticker = db.stickerQueries.stickerById(stickerId).executeAsOneOrNull()
                ?: return@transaction false
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(
                localId = clientId,
                cid = conversationId,
                senderId = senderId,
                // The reply the composer holds, as sendDerived carries it.
                parent = parent,
                type = MessageType.STICKER,
                body = null,
                now = now,
            )
            db.stickerQueries.insertRefLocal(clientId, stickerId, sticker.width, sticker.height, sticker.emoji, sticker.animated)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            db.conversationQueries.bumpLocalPending(now, Preview.of("Sticker"), senderId, conversationId)
            true
        } // ← durable HERE

        if (!queued) return null

        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)
        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /** Send the device's current position — the same transaction again. */
    suspend fun sendLocation(conversationId: String, lat: Double, lng: Double, label: String? = null, parent: String? = null): String {
        val clientId = Uuid.random().toString()
        val senderId = requireNotNull(session.peek()?.userId) { "cannot send without a session" }
        val now = clock.nowMillis()
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(type = MessageType.LOCATION, parentMessageId = parent, location = SendLocationPayload(lat, lng, label)),
        )

        write.transaction {
            db.conversationQueries.insertStubIfAbsent(conversationId, "dm")
            db.messageQueries.insertPendingMedia(
                localId = clientId,
                cid = conversationId,
                senderId = senderId,
                // The reply the composer holds.
                parent = parent,
                type = MessageType.LOCATION,
                body = null,
                now = now,
            )
            db.cardQueries.insertLocationLocal(clientId, lat, lng, label)
            // The expiry stamp: one SQL statement, row only when the timer is on.
            db.expiryQueries.stampLocal(localId = clientId, now = now, cid = conversationId)
            db.outboxQueries.enqueue(OpType.MSG_SEND, clientId, conversationId, payload, 0L, now)
            db.conversationQueries.bumpLocalPending(now, Preview.of(label ?: "Location"), senderId, conversationId)
        } // ← durable HERE
        HaltPoints.haltIfArmed(HaltPoints.OUTBOX_COMMITTED)

        ClientLog.outboxEnqueued(clientId, conversationId, OpType.MSG_SEND)
        scheduler.ensureScheduled()
        wake()
        return clientId
    }

    /**
     * `msg.edit` and `msg.delete` get their own outbox rows — they are not
     * idempotent-by-recomputation — keyed by the `outbox_client_op` unique index so an edit and
     * a send for the same message can coexist.
     *
     * Read and delivered watermarks get no outbox row: they are monotonic last-write-wins
     * scalars, so a queue of them is a queue of redundant values.
     */
    private suspend fun queueOp(localId: String, op: String, payload: String) {
        val row = write.write { db.messageQueries.byLocalId(localId).executeAsOneOrNull() } ?: return
        write.write { db.outboxQueries.enqueueOrReplace(op, localId, row.conversation_id, payload, 0L, clock.nowMillis()) }
        scheduler.ensureScheduled()
        wake()
    }

    /**
     * Rewrites the queued payload and the local body in place, leaving `client_id`,
     * `created_at` and queue position unchanged, and does not mark it edited. Returns false
     * once the message has a `seq`, at which point the caller must publish a real `msg.edit`
     * instead.
     */
    suspend fun editUnacknowledged(localId: String, body: String): Boolean = write.transaction {
        val row = db.messageQueries.byLocalId(localId).executeAsOneOrNull() ?: return@transaction false
        if (row.seq != null) return@transaction false
        // The parent is carried over from the row rather than dropped: this rewrites the
        // payload WHOLESALE, so a field omitted here is a field the send loses. Editing an
        // unacknowledged reply must not silently turn it into a top-level message.
        val payload = SkeinJson.encodeToString(
            SendPayload.serializer(),
            SendPayload(
                type = "text",
                body = body,
                parentMessageId = row.parent_message_id,
                scheduledAt = row.scheduled_at?.let(Timestamps::formatIso),
            ),
        )
        db.outboxQueries.editQueuedSend(payload, localId)
        db.messageQueries.updatePendingBody(body, localId)
        db.conversationQueries.bumpLocalPending(row.local_created_at, Preview.of(body), row.sender_id, row.conversation_id)
        true
    }

    companion object {
        /**
         * How many conversations one forward gesture may name.
         *
         * An interface bound, and honestly so. The server sees N unrelated sends and has
         * nothing to group — there is no forward frame, no `source_message_id` on the wire and
         * no server-side gesture to count — so this number exists to make bulk redistribution
         * require deliberate, repeated effort, and the server's actual protection against it is
         * the `send` limiter it already applies to every message anybody types.
         */
        const val MAX_FORWARD_DESTINATIONS = 5

        /**
         * Ordinary mode for [pageFlow]/[reactionsFlow]'s `ceiling` — the same sentinel
         * `messagePage`'s `COALESCE(seq, …)` collapses a pending row to, so `<=` admits every
         * row and the window is the newest [pageFlow] `limit` of them. Written as the literal
         * rather than `Long.MAX_VALUE` for symmetry with the SQL it is compared against.
         */
        const val NO_CEILING: Long = 9223372036854775807L
    }
}
