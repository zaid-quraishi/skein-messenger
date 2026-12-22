package chat.skein.platform

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.ui.graphics.ImageBitmap
import chat.skein.media.InsertSource
import chat.skein.media.SniffedFormat
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Files, capture and pixels — the parts of media that `commonMain` genuinely cannot do. */
interface MediaPlatform {
    suspend fun ensureAudioPermission(): Boolean = true

    suspend fun ensureCameraPermission(): Boolean = true

    // --- files -------------------------------------------------------------

    /** `filesDir/outbox` — durable, never OS-reclaimable. Created on first access. */
    fun outboxDir(): String

    /** `cacheDir/media` — OS-reclaimable, everything in it re-fetchable. */
    fun cacheDir(): String

    suspend fun size(path: String): Long

    /** Streams the file. The caller consumes it exactly once. */
    fun source(path: String): ByteReadChannel

    /** Streams [from] to [path], creating parent directories. Overwrites. */
    suspend fun sink(path: String, from: ByteReadChannel)

    suspend fun delete(path: String)

    /** Relocates a file, returning false if it could not be relocated. */
    suspend fun move(from: String, to: String): Boolean

    /**
     * Absolute paths of the regular files directly under [dir]; empty if it does not exist.
     */
    suspend fun list(dir: String): List<String>

    /**
     * [originalQuality] skips the on-device downscale and nothing else: the decode, the
     * orientation bake and the re-encode all still run, because `Bitmap.compress` writes no
     * EXIF and a portrait photograph that skipped the rotation would arrive on its side with
     * `width`/`height` describing the coded pixels rather than the stored ones. That is the
     * client's exact mirror of the server's own treatment of the flag — `CreateAttachment`
     * passes a null `maxEdge` and still re-encodes — and it is why original quality never means
     * original bytes on either side.
     *
     * Defaulted so every existing call is byte-identical in behaviour.
     */
    suspend fun pickImage(originalQuality: Boolean = false, passthrough: Boolean = false): PickedMedia?

    suspend fun pickDocument(): PickedMedia?

    suspend fun capturePhoto(path: String): Boolean = false

    /** [capturePhoto]'s video: recorded into [path], at most `MediaCaps.VIDEO_BYTES` long. */
    suspend fun captureVideo(path: String): Boolean = false

    /**
     * Stages a file this app wrote itself (a capture) by its path, as a pick is staged:
     * routed, decoded or copied into a NEW outbox file with its thumbnail. Never through the
     * keyboard's [claim], whose URI guard rightly refuses this app's own authority. Null when
     * it cannot be read. The caller deletes [path] afterwards, so the result must not be
     * [path] itself.
     */
    suspend fun stageFile(path: String, originalQuality: Boolean): PickedMedia? = null

    suspend fun pickVisualBatch(max: Int): List<PickHandle> = emptyList()

    /** Stages one [pickVisualBatch] item as [pickImage]'s passthrough stages a single pick. */
    suspend fun stagePick(handle: PickHandle, originalQuality: Boolean): PickedMedia? = null

    @OptIn(ExperimentalFoundationApi::class)
    fun claim(content: TransferableContent): Claimed = Claimed(remaining = content, items = emptyList())

    /**
     * Whether this platform delivers keyboard, clipboard or drag content to a field at all. A
     * per-platform constant, never a state: a message field attaches its receiver whenever
     * this is true and for as long as the field exists. False by default — the desktop JVM
     * target has no input method to insert anything, [claim] refuses everything there, and
     * Compose Desktop's receiver node fails its own detach lifecycle when a screen holding one
     * is disposed (`AppLockComposeTest`'s thread case). Android says true.
     */
    val receivesContent: Boolean get() = false

    /**
     * Stages one [InsertedItem] the way [chat.skein.media.MediaStaging.stageVisual] stages a
     * picked one — sniffed, routed, copied or decoded, and staged into `outboxDir()` — or null
     * when nothing could be kept. Holds [InsertedItem.content] alive for exactly as long as
     * staging takes, which is what keeps the keyboard's URI grant valid until the bytes are
     * safely on this device.
     *
     * Defaulted to `null` for the same reason [claim] is defaulted to a refusal: the JVM target
     * has no content resolver to read a URI with.
     */
    suspend fun stageInserted(item: InsertedItem): Inserted? = null

    val recorder: VoiceRecorder

    /**
     * A small ARGB grid, downsampled to at most [maxEdge] on the longest side. Android decodes
     * it with `BitmapFactory` + `inSampleSize`; the DCT that turns it into a BlurHash is ~80
     * lines of pure Kotlin in `commonMain`.
     */
    suspend fun pixels(path: String, maxEdge: Int): PixelGrid

    /**
     * A local image file decoded for display, bounded to [maxEdge] on the longest side, or null
     * if it is missing or undecodable.
     *
     * Not an image-loading library, and this is the whole of the argument against one.
     * `Avatar`'s comment already records that this app has none. A thumbnail is ≤64 KB and
     * already sized, and the viewer decodes an original once with `inSampleSize` — on Android
     * that is `BitmapFactory.decodeFile` plus `asImageBitmap()`, three lines behind this
     * method.
     */
    suspend fun image(path: String, maxEdge: Int): ImageBitmap?

    /**
     * Hands [path] to whatever the device opens [mime] with, returning false when nothing will.
     */
    suspend fun openExternally(path: String, mime: String): Boolean

    /** Hand a coordinate to the platform's own maps app. */
    suspend fun openLocation(lat: Double, lng: Double, label: String?): Boolean = false

    /**
     * The app's own settings page, where a refused permission is turned back on: the
     * microphone's and the camera's notices offer it. False where there is none.
     */
    suspend fun openAppSettings(): Boolean = false

    /**
     * The device's current position, or null — for SENDING one's own location, coarse is
     * plenty. Callers must hold [ensureLocationPermission] first.
     */
    suspend fun currentLocation(): Pair<Double, Double>? = null

    /**
     * Runtime location permission, [MediaPlatform]'s ensure-first pattern. Default true where
     * no runtime model exists (JVM), matching its siblings.
     */
    suspend fun ensureLocationPermission(): Boolean = true

    /** The share sheet for [path], as the viewer's one action besides dismiss. */
    suspend fun share(path: String, mime: String): Boolean

    /**
     * The share sheet for a piece of TEXT — a group's invite link, today.
     *
     * A sibling of [share] rather than a parameter on it. That one hands over a file, which
     * means a `content://` URI, a `FileProvider`, a read grant and a MIME type to answer for; a
     * link has none of those. One method covering both would be two implementations sharing a
     * verb and nothing else.
     *
     * False when nothing on the device will take it — [share]'s own contract, and the caller
     * answers it the same way: say nothing, because Copy is the button right beside Share.
     */
    suspend fun shareText(text: String): Boolean

    /**
     * Writes [entries] into a zip archive at [path], returning false if it could not be
     * written. The one operation the conversation export needs and `commonMain` cannot perform.
     *
     * No new dependency. `java.util.zip` is JDK-provided on both of this project's targets;
     * what it is not is on `commonMain`'s classpath, which is the entire reason this is a seam
     * method rather than eight lines in the exporter. That keeps
     * [chat.skein.platform.Platform]'s standing rule — "One hand-written interface, not a
     * scattering of `expect fun`s" — and with it the property that this project ships zero
     * `expect`/`actual` declarations.
     */
    suspend fun archive(path: String, entries: List<ArchiveEntry>): Boolean

    /**
     * The in-bubble voice player.
     *
     * Voice is the one kind that does not go to an external app, because handing a
     * twelve-second voice note to the system media player — an app switch, a fullscreen
     * surface, a return trip — is a worse experience than any amount of code it saves. A
     * single `MediaPlayer` behind this seam is the code it does not save, and it is small.
     */
    val player: AudioPlayer
}

/**
 * One file inside an exported archive: the name it takes there, and where its bytes are now.
 *
 * [name] is constructed by the export and is never a value that came from a sender — see the
 * exporter's entry-name rule. "Sanitised for rendering", which is what the server guarantees
 * of `attachment.filename`, is a different claim from "safe as an archive path": the threat
 * here is a zip-slip on whoever extracts the file, in software that is not this application.
 */
data class ArchiveEntry(val name: String, val sourcePath: String)

/** Where the one voice note this device is playing has got to. */
data class AudioPlayback(val path: String, val positionMs: Long, val durationMs: Long, val playing: Boolean)

/**
 * One clip at a time, deliberately.
 *
 * A chat can hold hundreds of voice notes and every one of them is a row that may be on
 * screen; a player per bubble would be a `MediaPlayer` per row and a codec handle the device
 * would eventually refuse to give out. So this is a *singleton* whose [playback] names the
 * path it is on, and a bubble renders itself as playing exactly when that path is its own —
 * which also gives "starting one stops the other" for free, with no coordination between
 * bubbles that do not know about each other.
 */
interface AudioPlayer {
    /**
     * Null when nothing is loaded. Ticks while playing, so a bubble's progress track is a
     * plain `collectAsState` and not a timer the UI has to own.
     */
    val playback: StateFlow<AudioPlayback?>

    /** Plays [path], or pauses/resumes it when it is already the loaded clip. */
    suspend fun toggle(path: String)

    /** Releases the underlying player. Called when the conversation leaves the screen. */
    fun stop()
}

/** Rejects playback the same way [NotImplementedMediaPlatform] rejects everything else. */
object NoAudioPlayer : AudioPlayer {
    override val playback: StateFlow<AudioPlayback?> = MutableStateFlow(null)

    override suspend fun toggle(path: String) = Unit

    override fun stop() = Unit
}

/** One item a multi-pick chose, not yet read: a content URI on Android. */
data class PickHandle(val uri: String)

/** What a picker hands back: a readable local path plus what the OS knows about it. */
data class PickedMedia(
    val path: String,
    val mime: String,
    /**
     * The staged file's size; for an [overCap] source, the size its provider stated, or 0 when
     * it stated none.
     */
    val size: Long,
    val width: Long? = null,
    val height: Long? = null,
    val durationMs: Long? = null,
    /**
     * The name the sender's own file has, read from `OpenableColumns.DISPLAY_NAME` by the
     * document picker and by nothing else.
     */
    val name: String? = null,
    val animated: Boolean = false,
    val borderless: Boolean = false,
    val overCap: Boolean = false,
)

/**
 * What [MediaPlatform.claim] decided about one piece of content the keyboard, the clipboard or
 * a drag offered: the item(s) this device will try to stage, and what must still reach the
 * text field as an ordinary paste. [remaining] is `contentReceiver`'s own return value — the
 * field types `commitContent` returns `false` for, exactly, when [items] is empty.
 */
@OptIn(ExperimentalFoundationApi::class)
data class Claimed(val remaining: TransferableContent?, val items: List<InsertedItem>)

@OptIn(ExperimentalFoundationApi::class)
data class InsertedItem(
    val uri: String,
    val declaredType: String,
    val source: InsertSource,
    /**
     * Nullable rather than the platform seam's own always-real value, on purpose:
     * `chat.skein.ui.ConversationViewModel.onInserted` never dereferences this — it only ever
     * reads [source] — and neither does `MediaStaging.stageInserted`, so a JVM test can
     * construct an [InsertedItem] with `null` here and exercise every bit of `commonMain` logic
     * this class feeds.
     */
    val content: TransferableContent?,
)

/**
 * What [MediaPlatform.stageInserted] produced: a [PickedMedia] — carrying its own
 * [PickedMedia.animated]/[PickedMedia.borderless] — plus [format] and [transparent], the two
 * facts nothing else on [PickedMedia] holds and the staging pipeline still needs downstream:
 * [format] for the "GIF"/"Sticker" label, and [transparent] for the thumbnail's own format
 * choice, which a merely-transparent image that fails the stricter sticker-shaped test —
 * [PickedMedia.borderless] — still needs answered.
 */
data class Inserted(val picked: PickedMedia, val format: SniffedFormat, val transparent: Boolean)

/** Row-major ARGB, [width] * [height] entries. */
data class PixelGrid(val width: Int, val height: Int, val argb: IntArray) {
    /**
     * Value semantics, because [argb] is an array and the generated equals compares identity.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (other is PixelGrid && width == other.width && height == other.height && argb.contentEquals(other.argb))

    override fun hashCode(): Int = (width * PRIME + height) * PRIME + argb.contentHashCode()

    private companion object {
        const val PRIME = 31
    }
}

/**
 * The voice recorder. Declared here so [MediaPlatform] is the whole seam rather than one
 * interface plus a later second one.
 */
interface VoiceRecorder {
    val mime: String

    /**
     * Begins recording to [path]; throws [MicrophoneRefused] when the permission is refused.
     */
    suspend fun start(path: String)

    /**
     * Stops, finalises the file, and returns its duration in milliseconds — read from the
     * finalised container, never from an elapsed wall clock. Null if nothing was recorded.
     */
    suspend fun stop(): Long?

    /**
     * Abandons the recording into [path] and deletes the file. A recording into any other path
     * is not this caller's and goes on: the recorder is one per process, and a cancelled start
     * must never stop another screen's recording.
     */
    suspend fun cancel(path: String)
}

/**
 * The microphone permission is refused: [VoiceRecorder.start]'s one typed failure, so the
 * composer can say so and offer Settings rather than do nothing. Every other failure (a busy
 * or broken recorder) stays a plain exception, which the mic answers by being ready again.
 */
class MicrophoneRefused : Exception("RECORD_AUDIO was not granted")

/**
 * Rejects every call with the same message rather than silently succeeding.
 *
 * Used by [chat.skein.platform.Platform] implementations that have no media stack — the JVM
 * target, whose whole purpose is running the spine headless. A no-op implementation would let
 * a test believe it had staged a file, which is the failure this exists to make loud.
 */
object NotImplementedMediaPlatform : MediaPlatform {
    private fun no(what: String): Nothing = throw UnsupportedOperationException("$what is not available on this platform")

    override fun outboxDir(): String = no("outboxDir")

    override fun cacheDir(): String = no("cacheDir")

    override suspend fun size(path: String): Long = no("size")

    override fun source(path: String): ByteReadChannel = no("source")

    override suspend fun sink(path: String, from: ByteReadChannel): Unit = no("sink")

    override suspend fun delete(path: String): Unit = no("delete")

    override suspend fun move(from: String, to: String): Boolean = no("move")

    override suspend fun list(dir: String): List<String> = no("list")

    override suspend fun pickImage(originalQuality: Boolean, passthrough: Boolean): PickedMedia? = no("pickImage")

    override suspend fun pickDocument(): PickedMedia? = no("pickDocument")

    override val recorder: VoiceRecorder = object : VoiceRecorder {
        override val mime: String get() = no("recorder.mime")

        override suspend fun start(path: String) = no("recorder.start")

        override suspend fun stop(): Long? = no("recorder.stop")

        override suspend fun cancel(path: String) = no("recorder.cancel")
    }

    override suspend fun pixels(path: String, maxEdge: Int): PixelGrid = no("pixels")

    override suspend fun image(path: String, maxEdge: Int): ImageBitmap? = no("image")

    override suspend fun openExternally(path: String, mime: String): Boolean = no("openExternally")

    override suspend fun share(path: String, mime: String): Boolean = no("share")

    /**
     * Throws for [share]'s reason: a headless target that reached a share sheet took a wrong
     * turn, and a silent `true` would let it believe a link had gone somewhere.
     */
    override suspend fun shareText(text: String): Boolean = no("shareText")

    /**
     * The one member besides [player] that answers rather than throwing, and the answer is
     * false rather than a silent success.
     *
     * A throw would be wrong here for the reason the rest of this object throws: it must never
     * let a caller believe something happened. `false` says exactly that nothing did — the
     * same contract [share] and [openExternally] already carry for a device with nothing to
     * hand a file to — so a headless target that reaches the export path reports a failed
     * archive instead of pretending to have written one.
     */
    override suspend fun archive(path: String, entries: List<ArchiveEntry>): Boolean = false

    /**
     * The one member that answers rather than throwing: a headless spine that renders no
     * bubbles still has a `player` read off it by any UI state that happens to be built.
     */
    override val player: AudioPlayer = NoAudioPlayer
}
