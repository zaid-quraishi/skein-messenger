package chat.skein.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.ui.graphics.ImageBitmap
import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
import chat.skein.data.StagedMedia
import chat.skein.media.InsertSource
import chat.skein.media.MAX_PICK
import chat.skein.media.StagedBatch
import chat.skein.media.StagingResult
import chat.skein.platform.Claimed
import chat.skein.platform.InsertedItem
import chat.skein.platform.MicrophoneRefused
import chat.skein.platform.WindowChrome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Composing a media message: the one controller the conversation screen and the thread both
 * hold, so a keyboard GIF follows the same rules in either.
 *
 * What happens to an inserted item, by state. The keyboard's own refusal is never the answer in
 * a message field:
 *
 * | state when it arrives | answer |
 *
 * @param parent the message a media send replies to, read at send time: the conversation's reply
 *  target, or a thread's root.
 * @param isRequest whether the conversation is an unanswered message request, read live.
 * @param isEditing whether the screen is editing a sent message, read live.
 * @param onSent after a media message is committed: the conversation clears its reply target.
 */
class ComposerMedia(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val cid: String,
    private val parent: () -> String?,
    private val isRequest: () -> Boolean,
    private val isEditing: () -> Boolean = { false },
    private val mayCompose: () -> Boolean = { true },
    private val onSent: () -> Unit = {},
    private val send: suspend (staged: StagedMedia, caption: String?, parent: String?, albumId: String?) -> String =
        { staged, caption, replyTo, albumId -> container.messages.sendMedia(cid, staged, caption, replyTo, albumId) },
) {
    private val _media = MutableStateFlow<MediaCompose>(MediaCompose.Idle)
    val media: StateFlow<MediaCompose> = _media.asStateFlow()

    /**
     * The app's own line about an inserted item. Beside [media] rather than one of its states,
     * because a notice must show while a recording, a send or a preview carries on.
     * [MediaSheet] resolves it to a sentence; this class names no `Res.string` (the compiler
     * defect `MediaCompose`'s history records). [noticeDetail] carries the too-large payload
     * (its kind, size and limit), which the screen words in the phone's language: a sentence
     * built here was English whatever the language.
     */
    private val _notice = MutableStateFlow<InsertNoticeReason?>(null)
    val notice: StateFlow<InsertNoticeReason?> = _notice.asStateFlow()

    private val _noticeDetail = MutableStateFlow<StagingResult.TooLarge?>(null)
    val noticeDetail: StateFlow<StagingResult.TooLarge?> = _noticeDetail.asStateFlow()

    /** How many a [InsertNoticeReason.LeftOut] notice counts. */
    private val _noticeCount = MutableStateFlow(0)
    val noticeCount: StateFlow<Int> = _noticeCount.asStateFlow()

    /**
     * Keyboard items still in the lane, staging or sending: the sheet shows a quiet spinner.
     */
    private val _inserting = MutableStateFlow(0)
    val inserting: StateFlow<Int> = _inserting.asStateFlow()

    /**
     * The caption of the item on screen. It survives a replacement, which hands the new item
     * the same field, and nothing else. With no draft it is an idle field that nothing sends.
     */
    val caption: TextFieldState get() = (_media.value as? MediaCompose.Draft)?.current?.caption ?: idleCaption
    private val idleCaption = TextFieldState()

    /**
     * The staging a new item may cancel: a picked file compressing, a clipboard item staging,
     * or a replacement staging. Null or finished while a send commits or the recorder starts,
     * which must not be cancelled.
     */
    private var stagingJob: Job? = null

    /**
     * A multi-pick preparing. An insert never cancels it: the picks were made on purpose, so
     * the new item joins them.
     */
    private var batchJob: Job? = null

    /**
     * The items waiting to join a batch ([joinBatch]), owned here: a discard or a close ends
     * them, and each deletes its own staged file. Unowned, a join outlived a discard, read the
     * empty composer as "the pick came back empty", and reopened a preview.
     */
    private val joins = SupervisorJob(scope.coroutineContext[Job])

    private val lane = Channel<InsertedItem>(Channel.UNLIMITED)
    private var laneStarted = false

    /**
     * The original-quality switch, per-send and defaulting off. It is reset to off on every
     * transition back to [MediaCompose.Idle], because a sticky toggle silently uploads every
     * later photograph at full size over cellular. It is read at staging time, because the
     * downscale happens inside the picker's encoder.
     */
    private val _originalQuality = MutableStateFlow(false)
    val originalQuality: StateFlow<Boolean> = _originalQuality.asStateFlow()

    fun setOriginalQuality(on: Boolean) {
        _originalQuality.value = on
    }

    /**
     * The mic's gesture, owned here rather than by the screen: the recorder lives in this
     * controller, so a rebuilt screen (a rotation, a return from the viewer) finds a held or
     * locked recording again.
     */
    private val voiceState = MutableStateFlow(VoiceGesture())
    internal val voice: StateFlow<VoiceGesture> = voiceState.asStateFlow()

    /**
     * What the screen does for the gesture: the haptics and the hint ([VoiceEffect]'s own).
     */
    private val voiceCueFlow = MutableSharedFlow<VoiceEffect>(extraBufferCapacity = VOICE_CUES)
    internal val voiceCues: SharedFlow<VoiceEffect> = voiceCueFlow.asSharedFlow()

    /**
     * The screen is gone for good ([close]): a recorder that starts now is cancelled at once,
     * and a send that outlives the screen publishes nothing.
     */
    @Volatile
    private var closed = false

    init {
        scope.launch { container.foregrounded.collect { foreground -> if (!foreground) onInterrupted() } }
        scope.launch { container.callController.state.collect { call -> if (call.live()) onInterrupted() } }
    }

    fun attachVisual() = stage { container.staging.stageVisual(_originalQuality.value) }

    fun attachDocument() = stage { container.staging.stageDocument() }

    fun attachVisuals() {
        if (_media.value != MediaCompose.Idle || _inserting.value > 0) return
        _media.value = MediaCompose.Staging
        batchJob = scope.launch {
            val batch = runCatching {
                container.staging.stageVisuals(_originalQuality.value) { done, total ->
                    if (total > 1) _media.value = MediaCompose.Staging(done, total)
                }
            }.getOrElse {
                if (it is CancellationException) throw it
                StagedBatch(emptyList(), 0)
            }
            noticeLeftOut(batch)
            _media.value = if (batch.items.isEmpty()) MediaCompose.Idle else MediaCompose.Draft(batch.items.map { DraftItem(it) })
        }
    }

    /** The camera: a photo, at the HD switch's quality. */
    fun capturePhoto() = stage { container.staging.stageCapture(video = false, _originalQuality.value) }

    /** The camera's video, capped at the video byte limit by the capture itself. */
    fun captureVideo() = stage { container.staging.stageCapture(video = true) }

    /**
     * The field's `Modifier.contentReceiver` seam. Picks out the first image or video by its
     * DECLARED type, reading nothing; content with none is handed back unconsumed, so the
     * keyboard learns the insert did not happen. The field's listener passes the item to
     * [onInserted], which decides, and returns [Claimed.remaining] to the field.
     */
    @OptIn(ExperimentalFoundationApi::class)
    fun claimInsert(content: TransferableContent): Claimed = container.platform.media.claim(content)

    /**
     * Whether a message field attaches its receiver: the platform's constant (Android: yes).
     */
    val receivesContent: Boolean get() = container.platform.media.receivesContent

    /** One claimed item: the table in the class docblock. */
    fun onInserted(item: InsertedItem) {
        val current = _media.value
        val batch = batchJob?.takeIf { it.isActive }
        val drop = when {
            !mayCompose() -> InsertNoticeReason.Refused
            isEditing() -> InsertNoticeReason.NotInEdit
            current is MediaCompose.Recording -> InsertNoticeReason.FinishRecording
            current.isVoiceDraft() -> InsertNoticeReason.FinishRecording
            batch == null && current is MediaCompose.Staging && stagingJob?.isActive != true -> InsertNoticeReason.Busy
            else -> null
        }
        if (drop != null) {
            setNotice(drop)
            return
        }
        setNotice(null)
        when {
            batch != null -> joinBatch(item, batch)
            _inserting.value > 0 -> enqueue(item)
            current is MediaCompose.Draft -> replace(item, current)
            current is MediaCompose.Staging -> stageForPreview(item)
            item.source == InsertSource.KEYBOARD -> enqueue(item)
            else -> stageForPreview(item)
        }
    }

    /**
     * A new item over an open preview: the preview stays composed — so a caption field with
     * the keyboard up keeps it — while the new item stages. The replaced file is discarded
     * only once the new item is staged; a failure puts the old preview back.
     */
    private fun replace(item: InsertedItem, draft: MediaCompose.Draft) {
        stagingJob?.cancel()
        val kept = draft.copy(replacing = false)
        _media.value = draft.copy(replacing = true)
        stagingJob = scope.launch {
            when (val result = stageItem(item)) {
                is StagingResult.Staged -> if (kept.items.size > 1) {
                    append(kept, result.media)
                } else {
                    // Swap first, with no suspension before it: a replacement arriving during
                    // the discard below then keeps the NEW draft, never the file being
                    // deleted. The new item takes the same caption field, so the words and the
                    // keyboard stay.
                    _media.value = MediaCompose.Draft(listOf(DraftItem(result.media, kept.current.caption)))
                    withContext(NonCancellable) { container.staging.discard(kept.staged) }
                }

                StagingResult.Cancelled, StagingResult.Denied -> {
                    _media.value = kept
                    setNotice(InsertNoticeReason.Refused)
                }

                is StagingResult.TooLarge -> {
                    _media.value = kept
                    setNotice(InsertNoticeReason.TooLarge, result)
                }
            }
        }
    }

    private fun joinBatch(item: InsertedItem, batch: Job) {
        scope.launch(joins) {
            val result = stageItem(item)
            val staged = (result as? StagingResult.Staged)?.media
            try {
                batch.join()
                // A batch a discard or a close ended: the draft the item was to join is gone.
                if (batch.isCancelled) throw CancellationException("the batch was discarded")
            } catch (ended: CancellationException) {
                staged?.let { withContext(NonCancellable) { container.staging.discard(it) } }
                throw ended
            }
            val now = _media.value
            when (result) {
                is StagingResult.Staged -> when {
                    now is MediaCompose.Draft && !now.isVoiceDraft() -> append(now, result.media)

                    now == MediaCompose.Idle -> _media.value = MediaCompose.Draft(result.media)

                    else -> {
                        withContext(NonCancellable) { container.staging.discard(result.media) }
                        setNotice(InsertNoticeReason.Busy)
                    }
                }

                StagingResult.Cancelled, StagingResult.Denied -> setNotice(InsertNoticeReason.Refused)

                is StagingResult.TooLarge -> setNotice(InsertNoticeReason.TooLarge, result)
            }
        }
    }

    /**
     * What a pick left out, said, by its cause: one item too large to send is named as a
     * paste's is, its kind, its size and the limit; several too large are counted as too
     * large; those past the 30 are counted as past the limit; and both at once are counted
     * plainly, as left out.
     */
    private fun noticeLeftOut(batch: StagedBatch) {
        val tooLarge = batch.tooLarge.size
        val overLimit = batch.overLimit
        when {
            tooLarge == 1 && overLimit == 0 -> setNotice(InsertNoticeReason.TooLarge, batch.tooLarge.single())

            tooLarge > 0 && overLimit > 0 -> {
                _noticeCount.value = tooLarge + overLimit
                setNotice(InsertNoticeReason.LeftOutSome)
            }

            overLimit > 0 -> {
                _noticeCount.value = overLimit
                setNotice(InsertNoticeReason.OverLimit)
            }

            tooLarge > 0 -> {
                _noticeCount.value = tooLarge
                setNotice(InsertNoticeReason.LeftOut)
            }
        }
    }

    private suspend fun append(draft: MediaCompose.Draft, staged: StagedMedia) {
        if (draft.items.size >= MAX_PICK) {
            _media.value = draft.copy(replacing = false)
            withContext(NonCancellable) { container.staging.discard(staged) }
            // Past the limit, not too large.
            _noticeCount.value = 1
            setNotice(InsertNoticeReason.OverLimit)
            return
        }
        _media.value = draft.copy(items = draft.items + DraftItem(staged), replacing = false)
    }

    /**
     * Stages [item] for the preview, cancelling a picker or clipboard staging in flight: a
     * clipboard or drag item always previews, and so does anything that replaces a staging.
     */
    private fun stageForPreview(item: InsertedItem) {
        stagingJob?.cancel()
        _media.value = MediaCompose.Staging
        stagingJob = scope.launch {
            _media.value = when (val result = stageItem(item)) {
                is StagingResult.Staged -> MediaCompose.Draft(result.media)

                StagingResult.Cancelled, StagingResult.Denied -> {
                    setNotice(InsertNoticeReason.Refused)
                    MediaCompose.Idle
                }

                is StagingResult.TooLarge -> MediaCompose.Rejected(result)
            }
        }
    }

    /** Joins the keyboard lane, starting its one consumer on first use. */
    private fun enqueue(item: InsertedItem) {
        _inserting.update { it + 1 }
        if (!laneStarted) {
            laneStarted = true
            scope.launch {
                for (next in lane) {
                    try {
                        runLaneItem(next)
                    } finally {
                        _inserting.update { it - 1 }
                    }
                }
            }
        }
        lane.trySend(item)
    }

    /**
     * One lane item, staged and then placed. A frameless keyboard item sends at once, unless
     * the conversation is an unanswered request. Anything else opens the preview — or replaces
     * the one an earlier lane item opened, since the lane is in arrival order.
     */
    private suspend fun runLaneItem(item: InsertedItem) {
        when (val result = stageItem(item)) {
            is StagingResult.Staged -> {
                val staged = result.media
                val current = _media.value
                val sendsAtOnce = item.source == InsertSource.KEYBOARD && staged.borderless && !isRequest()
                when {
                    current.isVoiceDraft() -> {
                        container.staging.discard(staged)
                        setNotice(InsertNoticeReason.FinishRecording)
                    }

                    current is MediaCompose.Draft && current.items.size > 1 -> append(current, staged)

                    current is MediaCompose.Draft -> {
                        _media.value = MediaCompose.Draft(listOf(DraftItem(staged, current.current.caption)))
                        withContext(NonCancellable) { container.staging.discard(current.staged) }
                    }

                    sendsAtOnce -> sendInsertedAtOnce(staged)

                    current == MediaCompose.Idle || current is MediaCompose.Rejected -> _media.value = MediaCompose.Draft(staged)

                    // A send began committing meanwhile: the sheet is not free for a preview.
                    else -> {
                        container.staging.discard(staged)
                        setNotice(InsertNoticeReason.Busy)
                    }
                }
            }

            StagingResult.Cancelled, StagingResult.Denied -> setNotice(InsertNoticeReason.Refused)

            is StagingResult.TooLarge -> {
                if (_media.value == MediaCompose.Idle) {
                    _media.value = MediaCompose.Rejected(result)
                } else {
                    setNotice(InsertNoticeReason.TooLarge, result)
                }
            }
        }
    }

    /** Stages one item; a failure other than cancellation is a [StagingResult.Cancelled]. */
    private suspend fun stageItem(item: InsertedItem): StagingResult = runCatching { container.staging.stageInserted(item) }
        .getOrElse {
            if (it is CancellationException) throw it
            StagingResult.Cancelled
        }

    /**
     * A frameless keyboard item sends at once, like a tray sticker, with the reply target live
     * at that moment. It never touches [media]: the sheet may be showing something else
     * meanwhile.
     */
    private suspend fun sendInsertedAtOnce(staged: StagedMedia) {
        if (!mayCompose()) {
            container.staging.discard(staged)
            setNotice(InsertNoticeReason.Refused)
            return
        }
        // Through [send], as every other item is, so a caller that follows its sends sees this
        // one too.
        runCatching { send(staged, null, parent(), null) }
            .onSuccess {
                container.staging.committed(staged)
                onSent()
            }
            .onFailure {
                if (it is CancellationException) throw it
                container.staging.discard(staged)
                setNotice(InsertNoticeReason.Refused)
            }
    }

    internal fun onVoice(event: VoiceEvent, cue: (VoiceEffect) -> Unit = ::emitCue): VoiceGesture {
        val (next, effect) = voiceState.value.on(event)
        voiceState.value = next.copy(dx = 0f, dy = 0f)
        when (effect) {
            // Refused at once (the composer is not free): the press ends.
            VoiceEffect.Start -> if (!startRecording()) onVoice(VoiceEvent.StartFailed)

            VoiceEffect.StopAndSend -> stopRecordingAndSend()

            VoiceEffect.Cancel -> cancelRecording()

            VoiceEffect.CancelAndHint -> {
                cancelRecording()
                cue(VoiceEffect.Hint)
            }

            VoiceEffect.SlideCancel -> {
                cancelRecording()
                cue(VoiceEffect.SlideCancel)
            }

            VoiceEffect.Draft -> stopRecording()

            VoiceEffect.Recording, VoiceEffect.Hint, VoiceEffect.Lock -> cue(effect)

            null -> Unit
        }
        return next
    }

    /**
     * Starts the recorder, or answers false when the composer is not free. When the recorder
     * starts, the gesture learns it; a recording nobody is holding (a direct start) is
     * hands-free, so it shows locked. A recorder that starts after the app left the
     * foreground, after a call began, or after the screen closed is cancelled at once: nothing
     * records behind the user's back. A start that fails ends the press.
     */
    fun startRecording(): Boolean {
        if (_media.value != MediaCompose.Idle || _inserting.value > 0) return false
        _media.value = MediaCompose.Staging
        scope.launch {
            var refused = false
            val path = runCatching { container.staging.startVoice() }.getOrElse {
                if (it is CancellationException) throw it
                refused = it is MicrophoneRefused
                null
            }
            clearNotice(InsertNoticeReason.Busy)
            when {
                path == null -> {
                    _media.value = MediaCompose.Idle
                    if (refused) setNotice(InsertNoticeReason.MicOff)
                    onVoice(VoiceEvent.StartFailed)
                }

                closed || interrupted() -> {
                    withContext(NonCancellable) { container.staging.cancelVoice(path) }
                    _media.value = MediaCompose.Idle
                    onVoice(VoiceEvent.StartFailed)
                }

                else -> {
                    val gesture = voiceState.value
                    if (gesture.phase == VoicePhase.Idle && !gesture.cancelOnStart) {
                        // The gesture before the recording, so whoever sees Recording sees it
                        // Locked too: a stop that follows then ends both.
                        voiceState.value = VoiceGesture(VoicePhase.Locked, startedAt = monotonicNow())
                        _media.value = MediaCompose.Recording(path)
                    } else {
                        // A held press: Started may cancel a start the finger already left,
                        // which needs the recording published first.
                        _media.value = MediaCompose.Recording(path)
                        onVoice(VoiceEvent.Started(monotonicNow()))
                    }
                }
            }
        }
        return true
    }

    private fun emitCue(effect: VoiceEffect) {
        voiceCueFlow.tryEmit(effect)
    }

    /** Whether a recording must not run now: the app is in the background, or a call is on. */
    private fun interrupted(): Boolean = !container.foregrounded.value || container.callController.state.value.live()

    fun monotonicNow(): Long = container.platform.monotonicClock.elapsedRealtimeMillis()

    fun stopRecording() {
        val recording = _media.value as? MediaCompose.Recording ?: return
        voiceState.value = VoiceGesture()
        clearNotice(InsertNoticeReason.FinishRecording)
        _media.value = MediaCompose.Staging
        scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                val stopped = container.staging.stopVoice(recording.path).toCompose()
                when {
                    !closed -> _media.value = stopped
                    stopped is MediaCompose.Draft -> container.staging.discard(stopped.staged)
                }
            }
        }
    }

    /**
     * The release of a hold, or the locked recording's Send: stops through the staging's
     * `stopVoice`, then commits the note as [sendDraft] does. A recording too short to keep
     * ends as the stop's own `Cancelled`, and nothing is sent. A tapped Send is a committed
     * intent, so the stop and the commit both run to their end: leaving the chat during the
     * stop lost the note.
     */
    fun stopRecordingAndSend() {
        val recording = _media.value as? MediaCompose.Recording ?: return
        voiceState.value = VoiceGesture()
        clearNotice(InsertNoticeReason.FinishRecording)
        _media.value = MediaCompose.Staging
        scope.launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                // No suspension between the stop and the commit: the draft is never drawn.
                when (val stopped = container.staging.stopVoice(recording.path).toCompose()) {
                    !is MediaCompose.Draft -> if (!closed) _media.value = stopped

                    else -> if (mayCompose()) {
                        commit(stopped, parent(), albumId = null)
                    } else if (closed) {
                        container.staging.discard(stopped.staged)
                    } else {
                        _media.value = stopped
                        setNotice(InsertNoticeReason.Refused)
                    }
                }
            }
        }
    }

    fun onInterrupted() {
        if (_media.value is MediaCompose.Recording) stopRecording()
    }

    fun cancelRecording() {
        val recording = _media.value as? MediaCompose.Recording ?: return
        voiceState.value = VoiceGesture()
        clearNotice(InsertNoticeReason.FinishRecording)
        _media.value = MediaCompose.Idle
        scope.launch { container.staging.cancelVoice(recording.path) }
    }

    /**
     * Sending closed here: the group turned admins-only or the peer was blocked, and the
     * composer, which holds a recording's controls, is gone.
     */
    fun sendingClosed() {
        val now = _media.value
        when {
            now is MediaCompose.Recording -> cancelRecording()
            now.isVoiceDraft() -> discardDraft()
        }
    }

    /**
     * Whether the conversation is an unanswered request now: the preview then offers no "+".
     */
    val inRequest: Boolean get() = isRequest()

    /** The system bars the preview darkens. */
    val window: WindowChrome get() = container.platform.window

    /** The platform's emoji picker, for the preview's caption. */
    val emojiPicker: EmojiPickerUi get() = container.platform.emojiPicker

    /** The preview's strip: puts item [index] on screen. */
    fun select(index: Int) {
        val draft = _media.value as? MediaCompose.Draft ?: return
        if (index in draft.items.indices) _media.value = draft.copy(index = index)
    }

    /** The preview's × on the item on screen; the last one goes as a discard does. */
    fun removeCurrent() {
        val draft = _media.value as? MediaCompose.Draft ?: return
        if (draft.replacing) return
        if (draft.items.size <= 1) return discardDraft()
        val gone = draft.current
        val items = draft.items.filterIndexed { i, _ -> i != draft.index }
        _media.value = draft.copy(items = items, index = draft.index.coerceAtMost(items.lastIndex))
        scope.launch { container.staging.discard(gone.staged) }
    }

    /**
     * The preview's "+": more photos and videos, appended up to 30 in all. The draft stays on
     * screen while they stage, marked as [MediaCompose.Draft.replacing] so Send waits.
     */
    fun addVisuals() {
        val draft = _media.value as? MediaCompose.Draft ?: return
        if (draft.replacing || draft.items.size >= MAX_PICK) return
        _media.value = draft.copy(replacing = true)
        batchJob = scope.launch {
            val batch = runCatching { container.staging.stageVisuals(_originalQuality.value, max = MAX_PICK - draft.items.size) }
                .getOrElse {
                    if (it is CancellationException) throw it
                    StagedBatch(emptyList(), 0)
                }
            noticeLeftOut(batch)
            val now = _media.value as? MediaCompose.Draft
            if (now == null) {
                withContext(NonCancellable) { batch.items.forEach { container.staging.discard(it) } }
            } else {
                _media.value = now.copy(items = now.items + batch.items.map { DraftItem(it) }, replacing = false)
            }
        }
    }

    /** Throws the whole draft away, every item's file with it. */
    fun discardDraft() {
        val draft = _media.value
        stagingJob?.cancel()
        batchJob?.cancel()
        joins.cancelChildren()
        _media.value = MediaCompose.Idle
        _originalQuality.value = false
        idleCaption.clearText()
        clearDraftNotices()
        if (draft is MediaCompose.Draft) scope.launch { draft.items.forEach { container.staging.discard(it.staged) } }
    }

    private fun clearDraftNotices() {
        clearNotice(InsertNoticeReason.LeftOut)
        clearNotice(InsertNoticeReason.OverLimit)
        clearNotice(InsertNoticeReason.LeftOutSome)
        clearNotice(InsertNoticeReason.TooLarge)
    }

    /**
     * The screen that owns this controller is gone: its ViewModel was cleared, so [scope] is
     * cancelled. A recording is cancelled and its file deleted, a staging stops, and a draft's
     * files are discarded, on the app's scope, since this one is already gone. Without it the
     * one recorder stayed claimed and every later recording in any chat failed.
     */
    fun close() {
        closed = true
        val last = _media.value
        stagingJob?.cancel()
        batchJob?.cancel()
        joins.cancelChildren()
        _media.value = MediaCompose.Idle
        voiceState.value = VoiceGesture()
        if (last !is MediaCompose.Recording && last !is MediaCompose.Draft) return
        container.appScope.launch(NonCancellable) {
            when (last) {
                is MediaCompose.Recording -> container.staging.cancelVoice(last.path)
                is MediaCompose.Draft -> last.items.forEach { container.staging.discard(it.staged) }
                else -> Unit
            }
        }
    }

    /**
     * The notice's Settings: the app's own settings page, where a refused microphone or camera
     * permission is turned back on.
     */
    fun openPermissionSettings() {
        setNotice(null)
        scope.launch { container.platform.media.openAppSettings() }
    }

    /** Clears a notice without touching a draft that is not there. */
    fun dismissMediaNotice() {
        setNotice(null)
        if (_media.value is MediaCompose.Rejected) _media.value = MediaCompose.Idle
    }

    fun clearNotice(reason: InsertNoticeReason) {
        if (_notice.compareAndSet(reason, null)) _noticeDetail.value = null
    }

    private fun setNotice(reason: InsertNoticeReason?, detail: StagingResult.TooLarge? = null) {
        _noticeDetail.value = detail
        _notice.value = reason
    }

    /**
     * Sends the draft's items in order, one message each, each with its own caption when the
     * item takes one (not a voice note, not a frameless item — the server refuses a body on
     * either), and the reply parent on the first only. The preview closes when Send is tapped;
     * a failed write brings the unsent items back in front of the user, the first of them on
     * screen, and nothing is lost. HD resets after the last. Not while a replacement is
     * staging.
     */
    fun sendDraft() {
        val draft = _media.value as? MediaCompose.Draft ?: return
        if (draft.replacing) return
        if (!mayCompose()) {
            setNotice(InsertNoticeReason.Refused)
            return
        }
        val replyTo = parent()
        val albumId = if (draft.items.count { it.staged.albumMember() } >= 2) newAlbumId() else null
        _media.value = MediaCompose.Staging
        scope.launch(start = CoroutineStart.ATOMIC) { withContext(NonCancellable) { commit(draft, replyTo, albumId) } }
    }

    /**
     * [sendDraft]'s commit, on its own so a voice note's Send, whose stop must outlive the
     * screen, reaches it directly rather than through a launch a cancelled scope never runs.
     * The caller runs it in `NonCancellable`. After [close] nothing is published, and items a
     * failed write left unsent are discarded.
     */
    private suspend fun commit(draft: MediaCompose.Draft, parentId: String?, albumId: String?) {
        var replyTo = parentId
        var sent = 0
        for (item in draft.items) {
            val takesCaption = item.staged.kind != AttachmentKind.VOICE && !item.staged.borderless
            val text = if (takesCaption) item.caption.text.toString().trim().ifBlank { null } else null
            val album = albumId?.takeIf { item.staged.albumMember() }
            val failed = runCatching { send(item.staged, text, replyTo, album) }.exceptionOrNull()
            if (failed != null) break
            container.staging.committed(item.staged)
            if (sent == 0) onSent()
            sent++
            replyTo = null
        }
        if (closed) {
            draft.items.drop(sent).forEach { container.staging.discard(it.staged) }
            return
        }
        if (sent == draft.items.size) {
            _media.value = MediaCompose.Idle
            _originalQuality.value = false
            clearDraftNotices()
        } else {
            _media.value = MediaCompose.Draft(draft.items.drop(sent), index = 0)
        }
        // The moment a Busy notice asked the user to wait for is over.
        clearNotice(InsertNoticeReason.Busy)
    }

    /**
     * The preview's picture decoder: null on a platform with no decoder or a failed decode.
     */
    suspend fun decodeImage(path: String, maxEdge: Int): ImageBitmap? =
        runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    private fun stage(block: suspend () -> StagingResult) {
        if (_media.value != MediaCompose.Idle || _inserting.value > 0) return
        _media.value = MediaCompose.Staging
        stagingJob = scope.launch {
            val result = runCatching { block() }.getOrElse {
                if (it is CancellationException) throw it
                StagingResult.Cancelled
            }
            if (result == StagingResult.Denied) setNotice(InsertNoticeReason.CameraOff)
            _media.value = result.toCompose()
        }
    }
}

/**
 * The compose-a-media-message flow, as the things the sheet can be showing.
 *
 * A sealed hierarchy rather than a `Boolean` per state, because the states are genuinely
 * exclusive and two of them carry data the others do not. The app's own line about an inserted
 * item is [ComposerMedia.notice], beside these, not one of them.
 */
sealed interface MediaCompose {
    /** No sheet. The ordinary composer. */
    data object Idle : MediaCompose

    /**
     * A picker is open, a file is compressing, the recorder is starting, or a send is
     * committing; [done] of [total] while a multi-pick prepares. The companion,
     * `MediaCompose.Staging`, is the plain one with no count, and equals any `Staging(0, 0)`.
     */
    open class Staging(val done: Int = 0, val total: Int = 0) : MediaCompose {
        override fun equals(other: Any?): Boolean = other is Staging && other.done == done && other.total == total

        override fun hashCode(): Int = done * HASH_PRIME + total

        override fun toString(): String = "Staging(done=$done, total=$total)"

        companion object : Staging()
    }

    /** Recording into [path], which the caller hands back to stop or cancel. */
    data class Recording(val path: String) : MediaCompose

    /**
     * The confirm step: a preview, the caption field ([ComposerMedia.caption]), Send and
     * Discard. [replacing] while a newer item stages to take its place: the card stays on
     * screen with a progress mark, and Send waits.
     */
    data class Draft(val items: List<DraftItem>, val index: Int = 0, val replacing: Boolean = false) : MediaCompose {
        /** One item: a pick, a capture, a keyboard item. */
        constructor(staged: StagedMedia, replacing: Boolean = false) : this(listOf(DraftItem(staged)), 0, replacing)

        /** The item on screen. */
        val current: DraftItem get() = items[index]

        /** The item on screen's file. */
        val staged: StagedMedia get() = current.staged
    }

    /**
     * "Photo is too large to send: 31.4 MB (max 10.0 MB)": the payload, which the screen words
     * in the phone's language.
     */
    data class Rejected(val tooLarge: StagingResult.TooLarge) : MediaCompose
}

/** One item of a [MediaCompose.Draft], with its own caption. */
data class DraftItem(val staged: StagedMedia, val caption: TextFieldState = TextFieldState())

private const val HASH_PRIME = 31

/** Room for the gesture's cues between a screen's frames; one hold makes at most a few. */
private const val VOICE_CUES = 16

/** A still photo or video, the kind an album holds. */
private fun StagedMedia.albumMember(): Boolean = (kind == AttachmentKind.IMAGE || kind == AttachmentKind.VIDEO) && !animated && !borderless

/** A new album id: a lowercase UUID, the form the server stores and echoes. */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private fun newAlbumId(): String = kotlin.uuid.Uuid.random().toString().lowercase()

/** A kept recording waiting to be sent or discarded. */
private fun MediaCompose.isVoiceDraft(): Boolean = this is MediaCompose.Draft && staged.kind == AttachmentKind.VOICE

/** A recording running, or kept as a note: what [ComposerMedia.sendingClosed] ends. */
internal fun MediaCompose.holdsVoice(): Boolean = this is MediaCompose.Recording || isVoiceDraft()

private fun chat.skein.call.CallState.live(): Boolean = this !is chat.skein.call.CallState.Idle && this !is chat.skein.call.CallState.Ended

/** Why an inserted item was not used. */
enum class InsertNoticeReason {
    /**
     * Claimed, then it could not be staged or sent, or sending is closed here: "That can't be
     * sent here".
     */
    Refused,

    /** A voice message is recording: "Finish the voice message first". */
    FinishRecording,

    /** A sent message is being edited, and an edit cannot carry media. */
    NotInEdit,

    /** A send is committing or the recorder is starting: "Try again in a moment". */
    Busy,

    /**
     * Over the cap while a preview stays open: [ComposerMedia.noticeDetail] has the payload.
     */
    TooLarge,

    /** The camera permission was refused: nothing was launched. */
    CameraOff,

    /** The microphone permission was refused: nothing was recorded. */
    MicOff,

    /** Items of a multi-pick were too large to send: [ComposerMedia.noticeCount] of them. */
    LeftOut,

    /** Items past the 30 a draft holds: [ComposerMedia.noticeCount] of them. */
    OverLimit,

    /** Some too large and some past the 30: the neutral count of them all. */
    LeftOutSome,
}

private fun StagingResult.toCompose(): MediaCompose = when (this) {
    is StagingResult.Staged -> MediaCompose.Draft(media)

    // The user dismissed the picker, or the recorder captured nothing. Say nothing. A refused
    // camera permission says so, beside this, through the controller's notice.
    StagingResult.Cancelled, StagingResult.Denied -> MediaCompose.Idle

    is StagingResult.TooLarge -> MediaCompose.Rejected(this)
}
