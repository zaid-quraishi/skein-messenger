package chat.skein.outbox

import chat.skein.ClientLog
import chat.skein.data.MediaPaths
import chat.skein.data.MediaProgress
import chat.skein.data.MessageRepository
import chat.skein.data.ReactionRepository
import chat.skein.data.SessionStore
import chat.skein.data.SyncKeys
import chat.skein.data.Timestamps
import chat.skein.data.TransactionRunner
import chat.skein.data.replaceAll
import chat.skein.data.upsertFromServer
import chat.skein.db.SkeinDb
import chat.skein.debug.HaltPoints
import chat.skein.net.DerivePayload
import chat.skein.net.EditPayload
import chat.skein.net.Envelope
import chat.skein.net.MarkPayload
import chat.skein.net.MsgAck
import chat.skein.net.OpType
import chat.skein.net.Outcome
import chat.skein.net.PinPayload
import chat.skein.net.ReactPayload
import chat.skein.net.SendPayload
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
import chat.skein.net.SkeinJson
import chat.skein.net.StarPayload
import chat.skein.net.UploadPart
import chat.skein.net.UploadPayload
import chat.skein.net.VotePayload
import chat.skein.net.WireAttachment
import chat.skein.net.classify
import chat.skein.platform.Clock
import chat.skein.platform.MediaPlatform
import chat.skein.platform.NotImplementedMediaPlatform
import chat.skein.platform.OutboxScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The impure shell around [OutboxReducer].
 *
 * Exactly one app-scoped drain coroutine, guarded by a [Mutex]. Every other trigger —
 * connectivity, socket, foreground, FCM, WorkManager, user tap — calls [wake]; nothing else
 * touches the network on the outbox's behalf.
 *
 * There is no in-memory queue: the drain loop holds a cursor position for exactly one
 * iteration and recomputes it with [OutboxRepository.dueHeads].
 */
// The 14th collaborator (`reactions`) crosses detekt's constructorThreshold. This
// is the app's one wiring seam for the queue — every parameter is a distinct collaborator with
// exactly one call site (`AppContainer`), four of them already defaulted — so the count is the
// dependency graph, not a smell. Suppressed here rather than raising the global bar for classes
// that would deserve it.
@Suppress("LongParameterList")
class Sender(
    private val scope: CoroutineScope,
    private val db: SkeinDb,
    private val write: TransactionRunner,
    private val outbox: OutboxRepository,
    private val messages: MessageRepository,
    /** The optimistic chip's only other owner: `MarkFailed` drops it. */
    private val reactions: ReactionRepository,
    private val api: SkeinApi,
    private val session: SessionStore,
    private val clock: Clock,
    private val scheduler: OutboxScheduler,
    /** Reads the staged file the `att.upload` op streams. */
    private val media: MediaPlatform = NotImplementedMediaPlatform,
    /** Where upload byte counts go while a transfer is in flight; never persisted. */
    private val progress: MediaProgress = MediaProgress(),
    private val reducer: OutboxReducer = OutboxReducer(),
    private val onUnauthenticated: suspend () -> Unit = {},
    private val onSeqGap: suspend (String) -> Unit = {},
    /** Replying to a message request accepts it, and only the server knows that. */
    private val onAccepted: suspend (String) -> Unit = {},
) {
    private val mutex = Mutex()

    /**
     * Set by [stop] when a session ends, cleared by [start] when `boot()` establishes the next
     * one. `@Volatile` — the same reach for the cheap thing `NetworkFaults` makes rather than
     * pulling in `kotlin.concurrent.atomics` — because the write happens on whichever
     * coroutine called `endSession()` and the reads happen on the app-scoped drain coroutine,
     * and a publish a later read cannot see is the one failure this field must not have.
     */
    @Volatile
    private var stopped = false

    /** Conflated: several wakes inside the same second coalesce into one flush. */
    private val wakes = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 0, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private var state = OutboxState()

    init {
        scope.launch {
            // Every `while (true)` body inside the supervisor scope is wrapped in runCatching.
            // An uncaught throw here kills only this child, which means the outbox silently
            // stops sending and nothing reports it.
            wakes.collect {
                runCatching { drainOnce(DEFAULT_BUDGET) }
                    .onFailure { t -> if (t is CancellationException) throw t }
            }
        }
    }

    fun wake() {
        wakes.tryEmit(Unit)
    }

    /**
     * No more attempts on behalf of the account that is leaving.
     *
     * Called by `SessionStore.endSession()` immediately before the wipe transaction opens, and
     * the reason is the ack path rather than the send: [applyMessageAck] writes
     * `upsertFromServer` — a message row, and `applyAck` a conversation bump — inside its own
     * `write.transaction`, with no idea a session ended while its request was in the air.
     */
    fun stop() {
        stopped = true
    }

    /**
     * Undo [stop], because the handset is somebody's again.
     *
     * Called by `AppContainer.boot()`, which is the one path back in after a sign-in — the
     * same place `socket.connect()` sets `wanted` again after `endSession()` cleared it. NOT
     * folded into [wake]: every trigger in the app calls `wake()`, so clearing the flag there
     * would let a WorkManager wake-up a minute after a sign-out restart the drainer for an
     * account that has gone.
     */
    fun start() {
        stopped = false
    }

    /**
     * One drain pass. Takes the same [Mutex] the in-process loop takes, so
     * `OutboxWorker.doWork()` awaiting this cannot produce a second concurrent drainer.
     *
     * A no-op while [stop] holds, and re-checked per iteration rather than only on entry: a
     * pass already inside the loop would otherwise go on attempting the REST of its rows after
     * the session ended, which is the difference between "one request in the air" and "a
     * budget's worth".
     */
    suspend fun drainOnce(budget: Duration = DEFAULT_BUDGET) {
        if (stopped) return
        mutex.withLock {
            val deadline = clock.nowMillis() + budget.inWholeMilliseconds
            expireStale()
            state = state.copy(draining = true, passAborted = false)

            while (!stopped && clock.nowMillis() < deadline) {
                val rows = outbox.dueHeads()
                val transition = reducer.reduce(state, OutboxEvent.DueRowsLoaded(rows, clock.nowMillis()))
                state = transition.state
                val attempts = transition.effects.filterIsInstance<OutboxEffect.Attempt>()
                runEffects(transition.effects)
                if (attempts.isEmpty()) break

                // Both stops are read at the TOP of the iteration rather than at the point
                // that sets them — one exit instead of two, which is what keeps detekt's
                // LoopWithTooManyJumpStatements satisfied and reads better anyway. `stopped`
                // here is the finest grain the flag can have: the row below is a request that
                // has not been made yet, so the session that ended will not make it.
                for (effect in attempts) {
                    if (stopped || state.passAborted) break
                    val event = attempt(effect.row)
                    val next = reducer.reduce(state, event)
                    state = next.state
                    runEffects(next.effects)
                }
                if (stopped || state.passAborted) break
            }

            // Out of time with the network still working: the rows left over are due already, so
            // no timer is armed for them, and one slow upload is enough to get here.
            val outOfTime = !stopped && !state.passAborted && clock.nowMillis() >= deadline

            val done = reducer.reduce(state, OutboxEvent.Drained)
            state = done.state
            runEffects(done.effects.filterNot { it is OutboxEffect.LoadDueRows })
            if (outOfTime || done.effects.any { it is OutboxEffect.LoadDueRows }) wake()
        }
    }

    /**
     * The 24-hour expiry sweep and its one reconciliation, together.
     *
     * `MarkFailed` is where "a terminal react drops its optimistic chip" lives, and the sweep
     * is the one terminal path that never reaches it: `expireOlderThan` is a bulk `UPDATE` that
     * emits no event, so no effect is produced and `OutboxEvent.Expired` has no producer at
     * all. Left alone, an abandoned react leaves a chip claiming a reaction the server never
     * received — and no delta corrects it, because the react never reached the server, so the
     * message allocated no new `rev` and reappears in no sync batch. The chip would stand until
     * a reinstall.
     */
    suspend fun expireStale() {
        val sweep = outbox.expireStale()
        sweep.abandonedReacts.forEach { reactions.dropMine(it) }
        if (sweep.parkedOps.any { it in CONV_OPS }) resetConversationCursor()
    }

    private suspend fun resetConversationCursor() = session.remove(SyncKeys.CONVERSATIONS_SINCE)

    /** Each immediate-retry trigger: `clearBackoff()` then `wake()`. */
    suspend fun onTrigger(event: OutboxEvent) {
        val transition = reducer.reduce(state, event)
        state = transition.state
        runEffects(transition.effects)
    }

    suspend fun requeue(clientId: String) {
        outbox.requeueFailed(clientId)
        scheduler.ensureScheduled()
        wake()
    }

    private suspend fun attempt(row: OutboxRow): OutboxEvent {
        ClientLog.outboxAttempt(row.clientId, row.conversationId, (row.attempts + 1).toLong())

        val envelope = Envelope(
            v = chat.skein.net.PROTOCOL_VERSION,
            t = row.op,
            id = row.clientId,
            cid = row.conversationId,
            d = SkeinJson.parseToJsonElement(row.payload),
        )
        return try {
            when (row.op) {
                OpType.MSG_SEND -> attemptSend(row, envelope)

                OpType.MSG_EDIT -> attemptEdit(row, envelope)

                OpType.MSG_DELETE -> attemptDelete(row)

                OpType.ATT_UPLOAD -> attemptUpload(row, envelope)

                OpType.ATT_DERIVE -> {
                    val source = SkeinJson.decodeFromJsonElement(DerivePayload.serializer(), envelope.d).sourceAttachmentId
                    OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId, attachment = api.deriveAttachment(source)))
                }

                OpType.MSG_REACT -> attemptReact(row, envelope)

                OpType.MSG_STAR -> attemptStar(row, envelope)

                OpType.MSG_VOTE -> attemptVote(row, envelope)

                OpType.MSG_POLL_CLOSE -> attemptClosePoll(row)

                OpType.MSG_PIN -> attemptPin(row, envelope)

                OpType.CONV_SET_FOLDER -> {
                    api.setConversationFolder(row.conversationId, envelope.d)
                    OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
                }

                OpType.CONV_SET_ARCHIVED -> {
                    api.setConversationArchived(row.conversationId, envelope.d)
                    OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
                }

                OpType.CONV_SET_MARKED -> {
                    val mark = SkeinJson.decodeFromJsonElement(MarkPayload.serializer(), envelope.d)
                    if (mark.marked) api.markUnread(row.conversationId) else api.advanceRead(row.conversationId, mark.seq)
                    OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
                }

                /*
                 * The `client_id` IS the parked message's own, so it goes on the wire as the
                 * route segment with no payload at all. There is deliberately no
                 * `serverIdFor(row.clientId)` guard of [OpType.MSG_EDIT]'s kind: a scheduled
                 * message has no server message id by definition — that is what "parked" means
                 * — and the route is keyed on the `client_id` precisely so none is needed.
                 *
                 * The route answers `204` unconditionally, so this arm has no failure to
                 * classify beyond transport: already cancelled, already promoted, never
                 * existed and not yours all succeed, and the row is consumed.
                 */
                OpType.SCHED_CANCEL -> {
                    api.cancelScheduled(row.conversationId, row.clientId)
                    OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
                }

                else -> OutboxEvent.AttemptRejected(row, "unknown_op_${row.op}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SkeinApiException) {
            when (val outcome = classify(e.status, e.apiError.errorCode)) {
                is Outcome.Terminal -> OutboxEvent.AttemptRejected(row, outcome.reason)

                Outcome.Unauthenticated -> OutboxEvent.Unauthenticated(row)

                is Outcome.Transient -> OutboxEvent.AttemptFailed(
                    row,
                    outcome.reason,
                    clock.nowMillis(),
                    retryAfter = e.retryAfter(),
                )

                Outcome.Success -> OutboxEvent.AttemptFailed(row, "unexpected_success_without_body", clock.nowMillis())
            }
        } catch (e: Throwable) {
            // IO, timeout, DNS, TLS — all transient. Never terminal.
            OutboxEvent.AttemptFailed(row, e::class.simpleName, clock.nowMillis())
        }
    }

    private suspend fun attemptSend(row: OutboxRow, envelope: Envelope): OutboxEvent =
        if (SkeinJson.decodeFromJsonElement(SendPayload.serializer(), envelope.d).scheduledAt != null) {
            api.scheduleMessage(envelope)
            OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId, parked = true))
        } else {
            OutboxEvent.AttemptSucceeded(row, api.sendMessage(envelope).toSummary())
        }

    private suspend fun attemptEdit(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val body = SkeinJson.decodeFromJsonElement(EditPayload.serializer(), envelope.d).body
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val result = api.editMessage(messageId, body)
        return OutboxEvent.AttemptSucceeded(
            row,
            AckSummary(row.clientId, result.messageId, result.seq, result.rev, Timestamps.parseMillis(result.editedAt)),
        )
    }

    /**
     * The `msg.delete` arm — [attemptEdit] with no payload to decode, because the route takes
     * no body. It carries the same `awaiting_ack` guard and it is the same "not yet".
     *
     * No [Envelope] parameter, deliberately: this arm never had one to use, and taking it only
     * so the four extracted arms look alike would be a parameter no reader could account for.
     */
    private suspend fun attemptDelete(row: OutboxRow): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val result = api.deleteMessage(messageId)
        return OutboxEvent.AttemptSucceeded(
            row,
            AckSummary(row.clientId, result.messageId, result.seq, result.rev, Timestamps.parseMillis(result.deletedAt)),
        )
    }

    /**
     * The `att.upload` arm, out here on [attemptStar]'s rule. Its branch is the optional
     * thumbnail: a voice note and a document have none, so the second part is only built when
     * the staging step produced one.
     */
    private suspend fun attemptUpload(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val d = SkeinJson.decodeFromJsonElement(UploadPayload.serializer(), envelope.d)
        val attachment = api.uploadAttachment(
            meta = d.meta,
            // `application/octet-stream` on both parts because a declared type is not
            // evidence: the server sniffs the bytes with `finfo` and ignores what the part
            // claims. Asserting a type we have not verified would only make a mismatch look
            // like a server bug.
            file = UploadPart(media.size(d.path), OCTET_STREAM) { media.source(d.path) },
            thumb = d.thumbPath?.let { p -> UploadPart(media.size(p), OCTET_STREAM) { media.source(p) } },
            onProgress = { sent, total -> progress.publish(row.clientId, sent, total) },
        )
        return OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId, attachment = attachment))
    }

    private suspend fun attemptReact(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val emoji = SkeinJson.decodeFromJsonElement(ReactPayload.serializer(), envelope.d).emoji
        val result = if (emoji == null) api.clearReaction(messageId) else api.setReaction(messageId, emoji)
        return OutboxEvent.AttemptSucceeded(
            row,
            AckSummary(row.clientId, result.messageId, rev = result.rev, reactions = result.reactions),
        )
    }

    /**
     * The `msg.star` arm, **as a function rather than inline in [attempt]'s `when`**.
     *
     * Not a stylistic preference: `attempt()` sits one branch under detekt's
     * `CyclomaticComplexMethod` ceiling, and an arm with a guard and a verb choice in it is
     * three branches. Extracting keeps the dispatcher a dispatcher — the shape its `else` arm's
     * docblock describes — and leaves the next op the same room this one found. See
     * [OpType.MSG_STAR] for the design; this is only where it runs.
     */
    private suspend fun attemptStar(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val starred = SkeinJson.decodeFromJsonElement(StarPayload.serializer(), envelope.d).starred
        if (starred) api.starMessage(messageId) else api.unstarMessage(messageId)
        return OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
    }

    /**
     * A vote — [attemptStar]'s shape with a set in place of a boolean.
     *
     * The payload is the voter's whole option set, so a replay after a lost response leaves the
     * server exactly where one application would have. `PUT` is the only verb: an empty set is
     * a retraction and needs no second route, which is what keeps a malformed set from ever
     * being readable as one.
     */
    private suspend fun attemptVote(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val options = SkeinJson.decodeFromJsonElement(VotePayload.serializer(), envelope.d).options
        api.votePoll(messageId, options)
        return OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
    }

    /** A pin: [attemptStar]'s two-verb dispatch on the shared mark. */
    private suspend fun attemptPin(row: OutboxRow, envelope: Envelope): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        val pinned = SkeinJson.decodeFromJsonElement(PinPayload.serializer(), envelope.d).pinned
        if (pinned) api.pinMessage(messageId) else api.unpinMessage(messageId)
        return OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
    }

    /** Closing a poll: no payload to decode — the route takes no body. */
    private suspend fun attemptClosePoll(row: OutboxRow): OutboxEvent {
        val messageId = serverIdFor(row.clientId)
            ?: return OutboxEvent.AttemptFailed(row, "awaiting_ack", clock.nowMillis())
        api.closePoll(messageId)
        return OutboxEvent.AttemptSucceeded(row, AckSummary(row.clientId))
    }

    private suspend fun serverIdFor(clientId: String): String? = messages.byLocalId(clientId)?.server_id

    private suspend fun runEffects(effects: List<OutboxEffect>) {
        effects.forEach { effect ->
            when (effect) {
                is OutboxEffect.ApplyAck -> applyAck(effect.row, effect.ack)

                is OutboxEffect.MarkFailed -> {
                    // Permanent, not transient: the row is parked and will not be retried, so
                    // this is the last line that send will ever produce.
                    ClientLog.outboxFailed(effect.clientId, effect.conversationId, effect.reason)
                    outbox.markFailed(effect.id, effect.reason)
                    if (effect.op == OpType.ATT_UPLOAD || effect.op == OpType.ATT_DERIVE) {
                        outbox.failSendFor(effect.clientId, effect.reason)
                    }
                    if (effect.op == OpType.MSG_REACT) reactions.dropMine(effect.clientId)
                    if (effect.op == OpType.MSG_STAR) write.write { db.starredQueries.unstar(effect.clientId) }
                    if (effect.op in CONV_OPS) resetConversationCursor()
                }

                is OutboxEffect.Reschedule -> outbox.reschedule(effect.id, effect.attempts, effect.at, effect.reason)

                OutboxEffect.ClearBackoff -> outbox.clearBackoff()

                OutboxEffect.EnsureScheduled -> scheduler.ensureScheduled()

                OutboxEffect.CancelScheduled -> if (!outbox.hasQueued()) scheduler.cancel()

                OutboxEffect.ClearSession -> {
                    session.clear()
                    onUnauthenticated()
                }

                is OutboxEffect.Requeue -> outbox.requeueFailed(effect.clientId)

                OutboxEffect.LoadDueRows -> wake()

                is OutboxEffect.Attempt -> Unit

                // driven by drainOnce, not here
                OutboxEffect.AbortPass -> Unit // the loop reads state.passAborted
            }
        }
    }

    /**
     * Branching at the top. An `att.upload` response carries an attachment and none of the
     * message fields; a `msg.react` response carries a `rev` and a reaction list and none of
     * the rest; every other op carries the message fields.
     */
    private suspend fun applyAck(row: OutboxRow, ack: AckSummary) = when {
        // BEFORE the `row.op` cases, because a park's op IS `msg.send` — the one place in this
        // dispatch where the operation is decided by the payload rather than the column.
        ack.parked -> applyPark(row)

        row.op == OpType.ATT_UPLOAD -> applyUpload(row, ack)

        row.op == OpType.ATT_DERIVE -> applyDerive(row, ack)

        row.op == OpType.MSG_REACT -> applyReact(row, ack)

        // `msg.star` joins the `204`-with-no-body family rather than getting a handler: the
        // optimistic row was written at compose time in the same transaction as the queue row,
        // the route answers nothing, and the server's own answer reaches this device through
        // `GET /starred`. Consuming the queue row IS the whole acknowledgement. `msg.vote`
        // joins the same family for the same reason: the optimistic rows were written at
        // compose time in the same transaction as the queue row, and the server's authoritative
        // tally reaches this device through the message's own `rev` on the next sync or
        // `poll.update` frame. Consuming the queue row IS the whole acknowledgement — the
        // response body is deliberately not applied here, so there is exactly one path by which
        // a tally becomes local truth.
        row.op == OpType.CONV_SET_FOLDER || row.op == OpType.CONV_SET_ARCHIVED ||
            row.op == OpType.CONV_SET_MARKED ||
            row.op == OpType.SCHED_CANCEL || row.op == OpType.MSG_STAR ||
            row.op == OpType.MSG_VOTE || row.op == OpType.MSG_POLL_CLOSE ||
            row.op == OpType.MSG_PIN ->
            applyCoalesced(row)

        else -> applyMessageAck(row, ack)
    }

    /**
     * The park acknowledgement — one statement, and no message ack.
     *
     * A parked row exists in `scheduled_messages` and nowhere in the conversation's spine: it
     * has no `message_id`, no `seq` and no `rev`, and the local row already carries everything
     * the strip renders, written in the same transaction as this queue row at compose time. So
     * the acknowledgement's entire job is to consume the row that produced it — the strip entry
     * simply loses its pending indicator, because `scheduledStrip`'s `outbox` join now finds
     * nothing.
     */
    private suspend fun applyPark(row: OutboxRow) {
        write.write { db.outboxQueries.deleteIfUnchanged(row.id, row.payload) }
        ClientLog.outboxAcked(row.clientId, row.conversationId, null, (clock.nowMillis() - row.createdAt).takeIf { it >= 0 })
    }

    private suspend fun applyCoalesced(row: OutboxRow) {
        write.write { db.outboxQueries.deleteIfUnchanged(row.id, row.payload) }
        ClientLog.outboxAcked(row.clientId, row.conversationId, null, (clock.nowMillis() - row.createdAt).takeIf { it >= 0 })
    }

    /**
     * The `msg.react` acknowledgement — one transaction, three statements.
     *
     * It must not be [applyMessageAck]. That one writes `seq = ack.seq` and calls
     * `conversationQueries.applyAck`, which advances the conversation's counters, its
     * `sort_at`, and the sender's own read watermark. All three are forbidden for a reaction —
     * a react allocates a revision and changes nothing else — and the first would write `seq =
     * 0` over a real one, because a react ack carries no `seq` at all.
     */
    private suspend fun applyReact(row: OutboxRow, ack: AckSummary) = write.transaction {
        db.messageQueries.bumpRev(ack.rev, row.clientId)
        // The wire list is authoritative and COMPLETE: replace, never merge. An empty list is
        // a legitimate value — it is what a cleared reaction looks like.
        db.reactionQueries.replaceAll(row.clientId, ack.reactions.orEmpty(), ack.rev)
        /*
         * The same `ack_received` point [applyMessageAck] arms — no sixth point — but inside
         * this transaction, before the queue row is deleted, which is deliberately not where
         * [applyMessageAck] puts it.
         */
        HaltPoints.haltIfArmed(HaltPoints.ACK_RECEIVED)
        db.outboxQueries.deleteIfUnchanged(row.id, row.payload)
    }.also {
        ClientLog.outboxAcked(row.clientId, row.conversationId, null, (clock.nowMillis() - row.createdAt).takeIf { it >= 0 })
    }

    /**
     * The `att.upload` acknowledgement — one transaction, three statements, and no join at
     * drain time.
     *
     * `applyUploadResult` writes the server id together with the server's authoritative `kind`,
     * `mime`, `size`, `width`, `height`, `duration_ms` and `blurhash`, overwriting this
     * device's own pre-upload numbers: the server re-encodes the original and derives the kind
     * from its bytes, so its answers — not ours — are what every recipient sees.
     */
    private suspend fun applyUpload(row: OutboxRow, ack: AckSummary) {
        val attachment = ack.attachment ?: return
        bindAttachment(row, attachment)
        progress.clear(row.clientId)
        runCatching { stash(row, attachment.id) }
        ClientLog.outboxAcked(row.clientId, row.conversationId, null, (clock.nowMillis() - row.createdAt).takeIf { it >= 0 })
    }

    /**
     * The `att.derive` acknowledgement — [applyUpload] minus the two things only an upload has,
     * and both absences are load-bearing rather than tidiness.
     *
     * The shared half is [bindAttachment], and it is shared literally: a derived attachment is
     * an ordinary unbound attachment, so the row learns its server id and the queued send
     * learns which attachment to name through exactly the statements an upload uses.
     */
    private suspend fun applyDerive(row: OutboxRow, ack: AckSummary) {
        val attachment = ack.attachment ?: return
        bindAttachment(row, attachment)
        ClientLog.outboxAcked(row.clientId, row.conversationId, null, (clock.nowMillis() - row.createdAt).takeIf { it >= 0 })
    }

    /**
     * The three statements both attachment acks commit together, extracted so the derive
     * cannot drift from the upload it is a variant of.
     */
    private suspend fun bindAttachment(row: OutboxRow, attachment: WireAttachment) {
        write.transaction {
            db.attachmentQueries.applyUploadResult(
                serverId = attachment.id,
                kind = attachment.kind,
                mime = attachment.mime,
                size = attachment.size,
                width = attachment.width,
                height = attachment.height,
                durationMs = attachment.durationMs,
                blurhash = attachment.blurhash,
                // Schema v8. The SERVER's sanitised name, not the one this device staged: it
                // is what every other participant will be shown, so the sender's own chip must
                // not render a form that changes on the next sync. A derive answers null here
                // and that is correct — a forward copies bytes and names nothing.
                filename = attachment.filename,
                evicted = if (attachment.evicted) 1L else 0L,
                animated = if (attachment.animated) 1L else 0L,
                borderless = if (attachment.borderless) 1L else 0L,
                localId = row.clientId,
            )
            val send = db.outboxQueries.byClientIdAndOp(row.clientId, OpType.MSG_SEND).executeAsOneOrNull()
            if (send != null) {
                val payload = SkeinJson.decodeFromString(SendPayload.serializer(), send.payload)
                db.outboxQueries.updatePayload(
                    SkeinJson.encodeToString(SendPayload.serializer(), payload.copy(attachmentId = attachment.id)),
                    row.clientId,
                )
            }
            db.outboxQueries.deleteById(row.id)
        }
    }

    /**
     * Puts the sender's own original where every other attachment's lives —
     * `cacheDir/media/{serverId}` — and repoints the row at it, both paths together.
     *
     * A rename, not a copy: `filesDir` and `cacheDir` share a filesystem, so a 25 MB video is
     * never read twice. Leaving it in `filesDir/outbox` instead would put a permanent,
     * un-reclaimable copy of every photo the user ever sends in a directory whose entire
     * purpose is "things still waiting to be sent".
     */
    private suspend fun stash(row: OutboxRow, serverId: String) {
        // From the row already in hand, not from a re-read: its queue entry is gone by now.
        val d = SkeinJson.decodeFromString(UploadPayload.serializer(), row.payload)
        val target = MediaPaths.cached(media, serverId)
        val moved = media.move(d.path, target)
        val thumb = d.thumbPath?.let { source -> MediaPaths.cachedThumb(media, serverId).takeIf { media.move(source, it) } }
        write.write { db.attachmentQueries.setPaths(target.takeIf { moved }, thumb, row.clientId) }
    }

    /**
     * The body the user wants and the server does not have, or null when it has it.
     *
     * The server keeps the first body it accepts for a `client_id`. So an edit is still unsent
     * when it was made while this very attempt was in the air, and when the server answered from
     * an earlier attempt ([AckSummary.deduped]) and the message was edited since it was composed.
     * The second can be wrong in the harmless direction: the earlier attempt may already have
     * carried the edit, and then the same words are sent once more.
     */
    private fun unsentBody(row: OutboxRow, ack: AckSummary): String? {
        if (row.op != OpType.MSG_SEND && row.op != OpType.MSG_EDIT) return null
        val stored = db.outboxQueries.byId(row.id).executeAsOneOrNull() ?: return null
        val wanted = bodyOf(stored.payload)
        val behind = wanted != bodyOf(row.payload) || (ack.deduped && stored.edited == 1L)
        return if (behind) wanted.orEmpty() else null
    }

    private fun bodyOf(payload: String): String? = SkeinJson.decodeFromString(SendPayload.serializer(), payload).body

    /** The queue half of [applyMessageAck], inside its transaction: the row is done, or it
     *  becomes the edit it still owes — unless a later edit is already queued behind it. */
    private fun settle(row: OutboxRow, unsent: String?) {
        val later = db.outboxQueries.byClientIdAndOp(row.clientId, OpType.MSG_EDIT).executeAsOneOrNull()
        if (unsent == null || (later != null && later.id != row.id)) {
            db.outboxQueries.deleteById(row.id)
        } else {
            db.outboxQueries.becomeEdit(SkeinJson.encodeToString(EditPayload.serializer(), EditPayload(unsent)), row.id)
        }
    }

    /**
     * The `Acked` path as one `db.transaction`: the upsert, the conversation bump and the
     * queue-row removal commit together, so neither can be observed without the other.
     *
     * The HTTP response — not the socket echo — is what clears a pending entry. Applying an ack
     * is idempotent, never creates a message row (it carries no body), is a no-op for a
     * `client_id` with no local row, and never regresses a message already showing delivered or
     * read.
     */
    private suspend fun applyMessageAck(row: OutboxRow, ack: AckSummary) {
        val (gapCid, acceptedCid) = write.transaction {
            var gap: String? = null
            /*
             * The conversation this send has just accepted, or null — read here, inside the
             * same transaction that reads the frontier, because the row is already in hand and
             * one read answers both questions. Acted on after the commit, like the gap heal,
             * for the same reason: it is a network fetch.
             */
            var accepted: String? = null
            val existing = db.messageQueries.byLocalId(row.clientId).executeAsOneOrNull()
            val unsent = unsentBody(row, ack)
            if (existing != null) {
                // The pre-write frontier, read INSIDE the transaction so nothing can slide
                // between the read and the upsert. A send ack whose seq lands more than one
                // past it means a frame between them was lost — resync below, after commit.
                val localMax = db.messageQueries.maxSeq(existing.conversation_id).executeAsOneOrNull()?.max_seq ?: 0L
                if (row.op == OpType.MSG_SEND && ack.seq > localMax + 1) gap = existing.conversation_id
                // Gated on the STORED flag and on the send, so an ordinary message costs
                // nothing: an edit or a deletion accepts nothing server-side.
                if (row.op == OpType.MSG_SEND &&
                    db.conversationQueries.byId(existing.conversation_id).executeAsOneOrNull()?.request == 1L
                ) {
                    accepted = existing.conversation_id
                }
                val deleted = row.op == OpType.MSG_DELETE
                db.messageQueries.upsertFromServer(
                    localId = row.clientId,
                    serverId = ack.messageId,
                    cid = existing.conversation_id,
                    senderId = existing.sender_id,
                    parentId = existing.parent_message_id,
                    seq = ack.seq,
                    rev = ack.rev,
                    type = existing.type,
                    body = if (deleted) null else unsent ?: existing.body,
                    createdAt = if (row.op == OpType.MSG_SEND) ack.createdAt ?: existing.created_at else existing.created_at,
                    localCreatedAt = existing.local_created_at,
                    editedAt = if (row.op == OpType.MSG_EDIT) ack.createdAt ?: existing.edited_at else existing.edited_at,
                    deletedAt = if (deleted) ack.createdAt ?: clock.nowMillis() else existing.deleted_at,
                )
                // Sending advances the sender's own read watermark, so the sender's own message
                // never contributes to their own unread count.
                db.conversationQueries.clearMarkIfOwnMessageAdvances(existing.conversation_id, ack.seq)
                db.conversationQueries.applyAck(
                    ack.seq,
                    ack.rev,
                    ack.createdAt ?: clock.nowMillis(),
                    existing.conversation_id,
                )
                // The third of the three inbound attachment paths: a media send's ack carries
                // the same nine-key object `/sync` and `msg.new` do, and it lands through the
                // same `upsertFromServer` in the same transaction as its message. Idempotent
                // against the row `applyUpload` just wrote — the values are the server's in
                // both cases — and the one thing it can still change is `evicted`,
                // monotonically.
                ack.attachment?.let { db.attachmentQueries.upsertFromServer(it, row.clientId) }
            }
            settle(row, unsent)
            gap to accepted
        }
        HaltPoints.haltIfArmed(HaltPoints.ACK_RECEIVED)
        ClientLog.outboxAcked(
            row.clientId,
            row.conversationId,
            ack.seq,
            (clock.nowMillis() - row.createdAt).takeIf { it >= 0 },
        )
        /*
         * After the halt point and outside the transaction: the heal is a network fetch, and a
         * failure here must not re-fail a row whose ack already committed.
         */
        if (gapCid != null) {
            ClientLog.seqGapDetected(gapCid, row.clientId)
            runCatching { onSeqGap(gapCid) }
                .onFailure { t -> if (t is CancellationException) throw t }
        }
        /*
         * The natural accept (see [onAccepted]) — outside the transaction and swallowed for
         * the gap heal's reason, one clause up: this is a metadata fetch, and a message whose
         * acknowledgement has already committed must never be re-failed by one. If it does not
         * land, the next lifecycle sync carries the same row; what the pull buys is that the
         * banner goes NOW rather than whenever that happens to be.
         */
        if (acceptedCid != null) {
            runCatching { onAccepted(acceptedCid) }
                .onFailure { t -> if (t is CancellationException) throw t }
        }
    }

    private companion object {
        val DEFAULT_BUDGET = 30.seconds

        const val OCTET_STREAM = "application/octet-stream"

        /**
         * The ops whose optimistic local write no delta is guaranteed to correct, and
         * therefore the ones whose abandonment resets the conversation cursor.
         *
         * `sched.cancel` is deliberately absent — see [resetConversationCursor].
         */
        val CONV_OPS = setOf(OpType.CONV_SET_FOLDER, OpType.CONV_SET_ARCHIVED, OpType.CONV_SET_MARKED)
    }
}

private fun SkeinApiException.retryAfter() = (apiError.retryAfter ?: 0).seconds

private fun MsgAck.toSummary() = AckSummary(clientId, messageId, seq, rev, Timestamps.parseMillis(createdAt), deduped = deduped)
