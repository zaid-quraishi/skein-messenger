package chat.skein.platform

import androidx.compose.ui.graphics.ImageBitmap
import io.ktor.util.cio.readChannel
import io.ktor.util.cio.writeChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.copyAndClose
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * A real file-backed [MediaPlatform] over two temporary directories.
 *
 * Deliberately not a mock returning canned answers: the outbox and repository tests are about
 * staged bytes surviving a retry, a boot sweep deleting the right files, and a download
 * landing where the store says it landed — all of which a mock would assert away.
 */
class TestMediaPlatform(private val root: File = Files.createTempDirectory("skein-media").toFile().also { it.deleteOnExit() }) :
    MediaPlatform {

    override fun outboxDir(): String = dir("outbox")

    override fun cacheDir(): String = dir("cache")

    override suspend fun size(path: String): Long = File(path).length()

    override fun source(path: String): ByteReadChannel = File(path).readChannel()

    override suspend fun sink(path: String, from: ByteReadChannel) {
        val file = File(path)
        file.parentFile?.mkdirs()
        from.copyAndClose(file.writeChannel())
    }

    /**
     * On IO, as `AndroidMediaPlatform.delete` is: a delete called in an already cancelled
     * coroutine then throws on entry here too, so the double cannot hide one.
     */
    override suspend fun delete(path: String) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { File(path).delete() }
    }

    override suspend fun move(from: String, to: String): Boolean {
        val target = File(to)
        target.parentFile?.mkdirs()
        return File(from).renameTo(target)
    }

    /**
     * The listing in the form the app builds its paths (`MediaPaths.staged`: the directory, a
     * slash, the name), as Android's `absolutePath` gives it. `absolutePath` here would be
     * Windows' own form, which no staged path ever equals, so the sweep's comparisons could
     * not be tested.
     */
    override suspend fun list(dir: String): List<String> = File(dir).listFiles()?.filter { it.isFile }?.map { "$dir/${it.name}" }.orEmpty()

    /**
     * The capture half is *programmable* rather than throwing.
     *
     * Group 12 left these as throws because a test that needed a picker was testing a group
     * that did not exist yet. It does now, and the staging pipeline in `commonMain` — caps,
     * kind derivation, thumb pathing, BlurHash, the voice round trip — is all JVM-testable as
     * long as something can stand in for the two operations that genuinely are not: showing a
     * system picker, and turning a JPEG into pixels.
     */
    var nextPick: (() -> PickedMedia?)? = null
    var nextDocument: (() -> PickedMedia?)? = null
    var nextPixels: ((String, Int) -> PixelGrid)? = null

    /**
     * Records what the last pick was asked for, so a test can assert the flag reached the seam
     * — the downscale itself is Android's and has no JVM implementation.
     */
    var lastPickOriginalQuality: Boolean? = null
        private set

    /**
     * The same record for [MediaPlatform.pickImage]'s `passthrough` flag — `stageVisual`'s own
     * request, unreachable by the story or avatar callers.
     */
    var lastPickPassthrough: Boolean? = null
        private set

    override suspend fun pickImage(originalQuality: Boolean, passthrough: Boolean): PickedMedia? {
        lastPickOriginalQuality = originalQuality
        lastPickPassthrough = passthrough
        return (nextPick ?: throw UnsupportedOperationException("pickImage")).invoke()
    }

    override suspend fun pickDocument(): PickedMedia? = (nextDocument ?: throw UnsupportedOperationException("pickDocument")).invoke()

    var cameraAllowed: Boolean = true
    var nextCapture: (suspend (path: String, video: Boolean) -> Boolean)? = null
    var captures: Int = 0
        private set

    override suspend fun ensureCameraPermission(): Boolean = cameraAllowed

    override suspend fun capturePhoto(path: String): Boolean = capture(path, video = false)

    override suspend fun captureVideo(path: String): Boolean = capture(path, video = true)

    private suspend fun capture(path: String, video: Boolean): Boolean {
        captures++
        return (nextCapture ?: throw UnsupportedOperationException("capture")).invoke(path, video)
    }

    var nextPickBatch: (suspend (max: Int) -> List<PickHandle>)? = null
    var nextStagePick: (suspend (PickHandle, Boolean) -> PickedMedia?)? = null

    override suspend fun pickVisualBatch(max: Int): List<PickHandle> =
        (nextPickBatch ?: throw UnsupportedOperationException("pickVisualBatch")).invoke(max)

    override suspend fun stagePick(handle: PickHandle, originalQuality: Boolean): PickedMedia? =
        (nextStagePick ?: throw UnsupportedOperationException("stagePick")).invoke(handle, originalQuality)

    /** When set, what [stageFile] hands back in place of its copy. */
    var nextStageFile: ((String) -> PickedMedia?)? = null

    /** Copies the capture into a new staged file, as the Android pipeline writes a new one. */
    override suspend fun stageFile(path: String, originalQuality: Boolean): PickedMedia? {
        nextStageFile?.let { return it(path) }
        val source = File(path).takeIf { it.length() > 0 } ?: return null
        val video = path.endsWith(".mp4")
        val staged = File(outboxDir(), "staged-${source.name}")
        source.copyTo(staged, overwrite = true)
        return PickedMedia(
            path = staged.absolutePath,
            mime = if (video) "video/mp4" else "image/jpeg",
            size = staged.length(),
            width = 640,
            height = 480,
        )
    }

    var nextStageInserted: (suspend (InsertedItem) -> Inserted?)? = null

    override suspend fun stageInserted(item: InsertedItem): Inserted? = nextStageInserted?.invoke(item)

    /**
     * Writes real bytes on `start` and reports a caller-set duration on `stop`, so a voice
     * staging test exercises the same size/cap/delete arithmetic a real recording would.
     *
     * A named class rather than an anonymous `object`, because a public `val` holding an
     * anonymous object is typed as its supertype and `bytes`/`durationMs` would be unreachable
     * from the tests that set them.
     */
    class TestVoiceRecorder : VoiceRecorder {
        override val mime: String = "audio/ogg"

        var bytes: ByteArray = ByteArray(1024)
        var durationMs: Long? = 1_500L

        /**
         * Holds `start` until completed: a recorder that starts late, after a permission
         * prompt.
         */
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        /** The file the last recording went into. */
        var path: String? = null
            private set

        /** A recording is running: `AndroidVoiceRecorder`'s single-shot guard. */
        var active = false
            private set

        var ioLatch: java.util.concurrent.CountDownLatch? = null

        @Volatile
        var inIo = false
            private set

        override suspend fun start(path: String) {
            check(!active) { "a recording is already in progress" }
            val latch = ioLatch
            if (latch != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    inIo = true
                    latch.await()
                    begin(path)
                }
                return
            }
            gate?.await()
            begin(path)
        }

        private fun begin(path: String) {
            this.path = path
            active = true
            File(path).also { it.parentFile?.mkdirs() }.writeBytes(bytes)
        }

        var stopLatch: java.util.concurrent.CountDownLatch? = null

        @Volatile
        var inStop = false
            private set

        override suspend fun stop(): Long? {
            val latch = stopLatch
            if (latch != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    inStop = true
                    latch.await()
                    active = false
                }
            }
            active = false
            return durationMs
        }

        override suspend fun cancel(path: String) {
            if (path == this.path) active = false
            File(path).delete()
        }
    }

    val testRecorder = TestVoiceRecorder()

    override val recorder: VoiceRecorder get() = testRecorder

    override suspend fun pixels(path: String, maxEdge: Int): PixelGrid =
        (nextPixels ?: throw UnsupportedOperationException("pixels")).invoke(path, maxEdge)

    /**
     * The render half records rather than pretends.
     *
     * `image` returns null — decoding a JPEG is one of the two things `commonMain` genuinely
     * cannot do, and there is no host-side bitmap to hand back — and the two hand-off calls
     * append to [opened]/[shared] so a test can assert that an evicted attachment's tap fired
     * no request and no intent, which is the only way that property is observable without a
     * device.
     */
    val opened = mutableListOf<Pair<String, String>>()
    val shared = mutableListOf<Pair<String, String>>()

    /**
     * [shareText]'s recording, kept apart from [shared] because they carry different things —
     * a path and a MIME type there, the text itself here.
     */
    val sharedText = mutableListOf<String>()

    override suspend fun image(path: String, maxEdge: Int): ImageBitmap? = null

    /** The coarse fix [currentLocation] answers: null is "no fix". */
    var location: Pair<Double, Double>? = null

    override suspend fun currentLocation(): Pair<Double, Double>? = location

    /** Every coordinate handed to the maps app, so a test sees a card's tap. */
    val openedLocations = mutableListOf<Pair<Double, Double>>()

    override suspend fun openLocation(lat: Double, lng: Double, label: String?): Boolean {
        openedLocations += lat to lng
        return true
    }

    override suspend fun openExternally(path: String, mime: String): Boolean {
        opened += path to mime
        return true
    }

    override suspend fun share(path: String, mime: String): Boolean {
        shared += path to mime
        return true
    }

    override suspend fun shareText(text: String): Boolean {
        sharedText += text
        return true
    }

    /**
     * Set to take over [archive] entirely, so an export's cleanup path is reachable
     * deterministically: return false for "the archive could not be written", or throw
     * `CancellationException` for the user stopping it part-way. Both must leave no file
     * behind, and neither is reproducible by racing a real export against a real cancel.
     */
    var onArchive: ((String, List<ArchiveEntry>) -> Boolean)? = null

    /**
     * A real zip, for this class's stated reason: the export tests are about which files ended
     * up in the archive under which names, and a recording double would assert that away.
     * `java.util.zip` is the same JDK API `AndroidMediaPlatform` uses, so what is exercised
     * here is the shape the device writes, including that a vanished source is skipped rather
     * than fatal.
     */
    override suspend fun archive(path: String, entries: List<ArchiveEntry>): Boolean {
        onArchive?.let { return it(path, entries) }
        val target = File(path)
        target.parentFile?.mkdirs()
        return runCatching {
            ZipOutputStream(target.outputStream().buffered()).use { zip ->
                entries.forEach { entry ->
                    val source = File(entry.sourcePath)
                    if (!source.isFile) return@forEach
                    zip.putNextEntry(ZipEntry(entry.name))
                    source.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            true
        }.getOrElse {
            target.delete()
            false
        }
    }

    /** The entry names of an archive this platform wrote — what an export test asserts on. */
    fun archiveNames(path: String): List<String> = ZipFile(File(path)).use { zip -> zip.entries().toList().map { it.name } }

    override val player: AudioPlayer = NoAudioPlayer

    /** Writes [bytes] to a staged path and returns it — what a real capture step would do. */
    fun stage(name: String, bytes: ByteArray): String {
        val file = File(outboxDir(), name)
        file.writeBytes(bytes)
        return "${outboxDir()}/$name"
    }

    fun exists(path: String): Boolean = File(path).exists()

    fun bytesAt(path: String): ByteArray = File(path).readBytes()

    private fun dir(name: String): String = File(root, name).also { it.mkdirs() }.absolutePath
}
