package chat.skein.media

import chat.skein.data.AttachmentKind
import chat.skein.data.MediaPaths
import chat.skein.data.StagedMedia
import chat.skein.platform.InsertedItem
import chat.skein.platform.MediaPlatform
import chat.skein.platform.MicrophoneRefused
import chat.skein.platform.PickedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/**
 * The per-kind byte caps, mirrored from `config/skein.php`'s `media.caps`.
 *
 * These are a courtesy, not the enforcement. The server checks the same numbers on data it can
 * vouch for, and answers `413 attachment_too_large` carrying `kind` and `cap_bytes` when it
 * disagrees. This copy exists so the common case never spends the user's uplink to learn what
 * the server would have said — a 40 MB video refused instantly beats one refused after four
 * minutes on a metered connection.
 */
object MediaCaps {
    // SI, round in the unit every size is shown in: the binary caps read "max 26.2 MB".
    const val IMAGE_BYTES = 10_000_000L
    const val VIDEO_BYTES = 25_000_000L
    const val DOCUMENT_BYTES = 25_000_000L
    const val VOICE_BYTES = 3_000_000L

    const val BORDERLESS_MAX_EDGE = 1024

    fun of(kind: String): Long = when (kind) {
        AttachmentKind.IMAGE -> IMAGE_BYTES
        AttachmentKind.VIDEO -> VIDEO_BYTES
        AttachmentKind.VOICE -> VOICE_BYTES
        else -> DOCUMENT_BYTES
    }

    /**
     * The kind a MIME type implies.
     *
     * Provisional exactly like every other number the client attaches: the server derives
     * `kind` from the bytes themselves and `applyUploadResult` overwrites this with the
     * server's answer. It exists so the bubble renders as a photo rather than a paperclip
     * before the round trip completes.
     */
    fun kindFor(mime: String): String {
        val type = mime.substringBefore('/').lowercase()
        return when (type) {
            "image" -> AttachmentKind.IMAGE
            "video" -> AttachmentKind.VIDEO
            else -> AttachmentKind.DOCUMENT
        }
    }
}

/**
 * Longest-edge targets, shared by the encoder and by the tests that check its arithmetic.
 */
object MediaScale {
    const val ORIGINAL_MAX_EDGE = 2048

    const val THUMB_MAX_EDGE = 512

    const val ORIGINAL_QUALITY = 80
    const val THUMB_QUALITY = 70

    /** The grid BlurHash's DCT runs over. 32×32 is 1024 pixels — the reference's own scale. */
    const val BLURHASH_GRID_EDGE = 32

    /**
     * The size [width]×[height] becomes when its longest edge is capped at [maxEdge],
     * preserving aspect ratio and never scaling up.
     *
     * Rounded rather than truncated, and never allowed to reach zero: a 4000×3 panorama
     * truncates its short edge to 0 at any sane cap, and `Bitmap.createScaledBitmap` throws on
     * a zero dimension — which would turn one pathological image into a crash on the compose
     * path.
     */
    fun fit(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (longest <= maxEdge || longest <= 0) return width to height
        val ratio = maxEdge.toDouble() / longest
        val w = (width * ratio + 0.5).toInt().coerceAtLeast(1)
        val h = (height * ratio + 0.5).toInt().coerceAtLeast(1)
        return w to h
    }

    /**
     * The `BitmapFactory.Options.inSampleSize` to decode at: the largest power of two that
     * still leaves both edges at or above [maxEdge], which is the contract that class
     * documents. Decoding straight to roughly the target size is what keeps a 48 MP photo off
     * the heap of a minSdk-24 device.
     */
    fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= maxEdge && height / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }
}

/**
 * What a staging attempt produced. Three outcomes because the UI has three things to say: a
 * bubble, nothing at all, or the sentence with the number in it.
 */
sealed interface StagingResult {
    data class Staged(val media: StagedMedia) : StagingResult

    /** The user dismissed the picker, or the recorder captured nothing. Say nothing. */
    data object Cancelled : StagingResult

    /**
     * Renders as "Video is too large to send: 35.7 MB (max 25.0 MB)" without hard-coding the
     * number. [actualBytes] is null when the source's provider stated no size: the sentence
     * then gives the limit alone rather than a size made up from where the copy stopped.
     */
    data class TooLarge(val kind: String, val capBytes: Long, val actualBytes: Long?) : StagingResult

    /** The camera permission was refused: nothing was launched. */
    data object Denied : StagingResult
}

/** What [MediaStaging.stageVisuals] kept, in order, and how many it left out. */
data class StagedBatch(
    val items: List<StagedMedia>,
    val leftOut: Int,
    /** The items left out for their size, each with its kind, size and limit. */
    val tooLarge: List<StagingResult.TooLarge> = emptyList(),
    /** How many were past the 30: left out for the limit, not their size. */
    val overLimit: Int = 0,
)

/** The most one multi-pick takes: well under every photo picker's limit. */
const val MAX_PICK = 30

/** pick → compress → thumbnail → BlurHash → [StagedMedia]. */
class MediaStaging(private val media: MediaPlatform) {

    /**
     * The staged files a composer holds and has not sent: each base path with its `.t`
     * sibling, from the moment this class makes or accepts it until it is sent ([committed]),
     * discarded, cancelled or deleted. The outbox sweep skips them, since a draft has no
     * attachment row to claim it. A set in a state flow, so every change is one atomic swap.
     */
    private val held = MutableStateFlow<Set<String>>(emptySet())

    /** What [held] names now, for the outbox sweep. */
    fun heldPaths(): Set<String> = held.value

    private fun hold(path: String) = held.update { it + path + (path + MediaPaths.THUMB_SUFFIX) }

    private fun release(path: String) = held.update { it - path - (path + MediaPaths.THUMB_SUFFIX) }

    /**
     * [staged] was sent: its attachment row claims it now, and nothing here needs to hold it.
     */
    fun committed(staged: StagedMedia) = release(staged.path)

    /**
     * Images and video, through the one picker contract that covers both. `null` from the seam
     * means the user dismissed the picker.
     *
     * [originalQuality] is the per-send toggle: the picker's encoder skips its downscale, and
     * the flag rides on to [StagedMedia] so the upload's `meta` can ask the server to skip its
     * own. It is decided before the picker rather than on the confirm step, because the
     * downscale happens inside the pick — a switch offered afterwards could only label bytes
     * that had already been scaled.
     */
    suspend fun stageVisual(originalQuality: Boolean = false): StagingResult =
        finish(media.pickImage(originalQuality, passthrough = true)?.neverBorderless(), originalQuality)

    /**
     * A photo or a video from the camera app. The permission first: with `CAMERA` declared,
     * Android refuses the capture intent outright while the grant is missing, so a refusal
     * launches nothing. The camera writes a temporary outbox file, which is staged by its path
     * through the same pipeline and [finish] a pick goes through, and is deleted whatever
     * happens: saved, cancelled (the camera may leave it empty or partial), or failed.
     */
    suspend fun stageCapture(video: Boolean, originalQuality: Boolean = false): StagingResult {
        if (!media.ensureCameraPermission()) return StagingResult.Denied
        val temp = MediaPaths.staged(media, "capture-${Uuid.random()}.${if (video) "mp4" else "jpg"}")
        hold(temp)
        try {
            val saved = runCatching { if (video) media.captureVideo(temp) else media.capturePhoto(temp) }.getOrElse { error ->
                if (error is kotlin.coroutines.cancellation.CancellationException) throw error
                false
            }
            if (!saved) return StagingResult.Cancelled
            return finish(media.stageFile(temp, originalQuality && !video)?.neverBorderless(), originalQuality && !video)
        } finally {
            withContext(NonCancellable) { media.delete(temp) }
            release(temp)
        }
    }

    suspend fun stageVisuals(
        originalQuality: Boolean = false,
        max: Int = MAX_PICK,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): StagedBatch {
        val chosen = media.pickVisualBatch(max)
        val taken = chosen.take(max)
        val overLimit = chosen.size - taken.size
        var leftOut = overLimit
        val tooLarge = mutableListOf<StagingResult.TooLarge>()
        val staged = mutableListOf<StagedMedia>()
        try {
            taken.forEachIndexed { i, handle ->
                onProgress(i + 1, taken.size)
                // stageInserted's rule: the copy runs to its end, and one that was cancelled
                // meanwhile deletes what it wrote before the cancellation goes on.
                val picked = withContext(NonCancellable) { media.stagePick(handle, originalQuality) }
                if (!currentCoroutineContext().isActive) {
                    // In NonCancellable: the platform deletes on IO, and entering IO from a
                    // cancelled coroutine throws before anything is deleted.
                    picked?.path?.let { path ->
                        withContext(NonCancellable) {
                            media.delete(path)
                            media.delete(path + MediaPaths.THUMB_SUFFIX)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                }
                when (val result = finish(picked?.neverBorderless(), originalQuality)) {
                    is StagingResult.Staged -> staged += result.media

                    is StagingResult.TooLarge -> {
                        leftOut++
                        tooLarge += result
                    }

                    StagingResult.Cancelled, StagingResult.Denied -> Unit
                }
            }
        } catch (cancelled: CancellationException) {
            // A cancelled pick leaves nothing behind.
            withContext(NonCancellable) { staged.forEach { discard(it) } }
            throw cancelled
        }
        return StagedBatch(staged, leftOut, tooLarge, overLimit)
    }

    /**
     * Documents, through SAF — [chat.skein.platform.MediaPlatform.pickImage] is visual only.
     */
    suspend fun stageDocument(): StagingResult = finish(media.pickDocument()?.neverBorderless())

    /**
     * One piece of content the keyboard, the clipboard or a drag handed the composer:
     * [chat.skein.platform.MediaPlatform.stageInserted] has already sniffed, routed, copied or
     * decoded and staged it by the time this runs, so this is [finish] alone — the same cap
     * check, thumbnail-presence check and [StagedMedia] assembly every other staging path
     * shares. `null` from the seam (an unrecognised format, a cancelled read, a URI grant that
     * died) is [StagingResult.Cancelled], which the caller shows as "That can't be sent here"
     * rather than as nothing happening at all — see
     * [chat.skein.ui.ConversationViewModel.onInserted].
     */
    suspend fun stageInserted(item: InsertedItem): StagingResult {
        val inserted = withContext(NonCancellable) { media.stageInserted(item) }
        if (!currentCoroutineContext().isActive) {
            // In NonCancellable, stageVisuals' reason.
            inserted?.picked?.path?.let { path ->
                withContext(NonCancellable) {
                    media.delete(path)
                    media.delete(path + MediaPaths.THUMB_SUFFIX)
                }
            }
            currentCoroutineContext().ensureActive()
        }
        return finish(inserted?.picked)
    }

    private fun PickedMedia.neverBorderless(): PickedMedia = if (borderless) copy(borderless = false) else this

    /**
     * Begins a voice note, returning the path it is being recorded into, or null if it could
     * not start — another recording is already running, or the recorder failed. A refused
     * microphone permission is thrown on as [chat.skein.platform.MicrophoneRefused], since the
     * composer says that one and offers Settings. The caller holds that path and hands it back
     * to [stopVoice] or [cancelVoice]; the recorder is stateful and single-shot, so there is
     * nothing to gain by hiding it further behind a handle type.
     */
    suspend fun startVoice(): String? {
        val path = MediaPaths.staged(media, Uuid.random().toString())
        hold(path)
        return runCatching { media.recorder.start(path) }.fold(
            onSuccess = { path },
            onFailure = { error ->
                if (error is kotlin.coroutines.cancellation.CancellationException) {
                    withContext(NonCancellable) { media.recorder.cancel(path) }
                    release(path)
                    throw error
                }
                media.delete(path)
                release(path)
                if (error is MicrophoneRefused) throw error
                null
            },
        )
    }

    /**
     * Finalises the recording. `duration_ms` comes from the recorder's own reading of the
     * finalised file, never from an elapsed wall clock: the two disagree by the encoder's
     * flush, and the recipient's scrubber is built from the number we send.
     */
    suspend fun stopVoice(path: String): StagingResult {
        val durationMs = media.recorder.stop()
        if (durationMs == null || durationMs <= 0) {
            media.delete(path)
            release(path)
            return StagingResult.Cancelled
        }
        val size = media.size(path)
        if (size <= 0) {
            media.delete(path)
            release(path)
            return StagingResult.Cancelled
        }
        if (size > MediaCaps.VOICE_BYTES) {
            media.delete(path)
            release(path)
            return StagingResult.TooLarge(AttachmentKind.VOICE, MediaCaps.VOICE_BYTES, size)
        }
        return StagingResult.Staged(
            StagedMedia(
                kind = AttachmentKind.VOICE,
                mime = media.recorder.mime,
                size = size,
                path = path,
                durationMs = durationMs,
            ),
        )
    }

    suspend fun cancelVoice(path: String) {
        media.recorder.cancel(path)
        media.delete(path)
        release(path)
    }

    /** Deletes both staged files — for a composer the user abandoned before sending. */
    suspend fun discard(staged: StagedMedia) {
        media.delete(staged.path)
        staged.thumbPath?.let { media.delete(it) }
        release(staged.path)
    }

    private suspend fun finish(picked: PickedMedia?, originalQuality: Boolean = false): StagingResult {
        if (picked == null) return StagingResult.Cancelled
        val kind = MediaCaps.kindFor(picked.mime)
        val cap = MediaCaps.of(kind)
        val size = media.size(picked.path)
        // The thumbnail is the staged file's sibling by definition — see [MediaPaths]. Derived
        // by suffixing the path the seam actually used rather than by re-deriving a token from
        // it: a separator assumption is exactly the kind of thing that works on one filesystem
        // and silently produces a null thumbnail on another.
        val thumbPath = (picked.path + MediaPaths.THUMB_SUFFIX).takeIf { kind in AttachmentKind.VISUAL }

        if (picked.overCap) {
            media.delete(picked.path)
            thumbPath?.let { media.delete(it) }
            // The provider's own size, when it stated one; none when it did not.
            return StagingResult.TooLarge(kind, cap, picked.size.takeIf { it > cap })
        }
        if (size <= 0) {
            media.delete(picked.path)
            thumbPath?.let { media.delete(it) }
            return StagingResult.Cancelled
        }
        if (size > cap) {
            media.delete(picked.path)
            thumbPath?.let { media.delete(it) }
            return StagingResult.TooLarge(kind, cap, size)
        }

        // Visual only. A document has no pixels and a voice note is not staged through here, so
        // neither pays for a decode that could only produce nothing.
        val blurhash = thumbPath?.let { thumb ->
            runCatching { BlurHash.encodeOrNull(media.pixels(thumb, MediaScale.BLURHASH_GRID_EDGE)?.compositedOverMidGrey()) }.getOrNull()
        }
        hold(picked.path)

        return StagingResult.Staged(
            StagedMedia(
                kind = kind,
                mime = picked.mime,
                size = size,
                path = picked.path,
                thumbPath = thumbPath?.takeIf { media.size(it) > 0 },
                width = picked.width,
                height = picked.height,
                durationMs = picked.durationMs,
                blurhash = blurhash,
                // Carried only for an image: video, documents and voice are pass-through
                // already, so there is no downscale for the flag to skip on either side and
                // asserting it on one would be a claim about work nobody did.
                original = originalQuality && kind == AttachmentKind.IMAGE,
                filename = picked.name,
                animated = picked.animated,
                borderless = picked.borderless,
            ),
        )
    }
}
