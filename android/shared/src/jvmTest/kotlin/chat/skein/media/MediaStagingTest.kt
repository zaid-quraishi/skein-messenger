package chat.skein.media

import androidx.compose.foundation.ExperimentalFoundationApi
import chat.skein.data.AttachmentKind
import chat.skein.data.MediaPaths
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.PixelGrid
import chat.skein.platform.TestMediaPlatform
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The staging pipeline and its arithmetic, on the JVM.
 *
 * What is deliberately not here: anything that needs a `Bitmap`. The decode, the EXIF rotation,
 * the JPEG encode and the video poster frame all live in `:androidApp`'s `MediaEncoder`, and
 * none of them can run under this rig — Robolectric's `Bitmap` shadow has no pixel buffer and
 * `Bitmap.compress` writes nothing, so a test asserting "the JPEG is under 64 KB" would assert
 * against a zero-byte file and pass for the wrong reason. The arithmetic those functions are
 * driven by is in [MediaScale] precisely so it can be tested here instead; what remains
 * genuinely manual is listed in the group's report.
 */
class MediaStagingTest {

    @Test
    fun `fit caps the longest edge and preserves the aspect ratio`() {
        assertEquals(2048 to 1536, MediaScale.fit(4032, 3024, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(1536 to 2048, MediaScale.fit(3024, 4032, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(512 to 288, MediaScale.fit(1920, 1080, MediaScale.THUMB_MAX_EDGE))
    }

    @Test
    fun `fit never scales up`() {
        assertEquals(800 to 600, MediaScale.fit(800, 600, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(1 to 1, MediaScale.fit(1, 1, MediaScale.THUMB_MAX_EDGE))
    }

    /** A zero dimension makes `Bitmap.createScaledBitmap` throw, so it must be unreachable. */
    @Test
    fun `fit never produces a zero edge on an extreme aspect ratio`() {
        val (width, height) = MediaScale.fit(20_000, 3, MediaScale.THUMB_MAX_EDGE)
        assertEquals(512, width)
        assertTrue(height >= 1, "a 20000x3 panorama must not scale its short edge to $height")
    }

    @Test
    fun `sampleSize is the largest power of two that keeps both edges at or above the target`() {
        assertEquals(1, MediaScale.sampleSize(2048, 1536, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(1, MediaScale.sampleSize(100, 100, MediaScale.ORIGINAL_MAX_EDGE))
        // 4032x3024 sampled by 2 is 2016x1512 — below 2048 on both edges, so 1 is correct.
        assertEquals(1, MediaScale.sampleSize(4032, 3024, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(2, MediaScale.sampleSize(4200, 4200, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(2, MediaScale.sampleSize(8000, 8000, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(4, MediaScale.sampleSize(9000, 9000, MediaScale.ORIGINAL_MAX_EDGE))
        assertEquals(64, MediaScale.sampleSize(4032, 3024, MediaScale.BLURHASH_GRID_EDGE))
    }

    @Test
    fun `sampleSize leaves enough pixels for the requested edge`() {
        for (edge in listOf(MediaScale.THUMB_MAX_EDGE, MediaScale.BLURHASH_GRID_EDGE)) {
            for (source in listOf(640, 1080, 3024, 4032, 8000)) {
                val sample = MediaScale.sampleSize(source, source, edge)
                assertTrue(source / sample >= edge || sample == 1, "sample $sample on $source for edge $edge")
            }
        }
    }

    @Test
    fun `kindFor maps the MIME family, defaulting to document`() {
        assertEquals(AttachmentKind.IMAGE, MediaCaps.kindFor("image/jpeg"))
        assertEquals(AttachmentKind.IMAGE, MediaCaps.kindFor("IMAGE/HEIC"))
        assertEquals(AttachmentKind.VIDEO, MediaCaps.kindFor("video/mp4"))
        assertEquals(AttachmentKind.DOCUMENT, MediaCaps.kindFor("application/pdf"))
        assertEquals(AttachmentKind.DOCUMENT, MediaCaps.kindFor("application/octet-stream"))
        // Audio picked as a *file* is a document; a voice note never comes through a picker.
        assertEquals(AttachmentKind.DOCUMENT, MediaCaps.kindFor("audio/ogg"))
    }

    @Test
    fun `caps match the server's config`() {
        assertEquals(10_000_000L, MediaCaps.of(AttachmentKind.IMAGE))
        assertEquals(25_000_000L, MediaCaps.of(AttachmentKind.VIDEO))
        assertEquals(25_000_000L, MediaCaps.of(AttachmentKind.DOCUMENT))
        assertEquals(3_000_000L, MediaCaps.of(AttachmentKind.VOICE))
    }

    // --- the pipeline -------------------------------------------------------

    @Test
    fun `a picked image is staged with its thumbnail and a BlurHash`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        val token = "tok-image"
        val path = platform.stage(token, ByteArray(4_096) { 1 })
        platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(20_000) { 2 })
        platform.nextPick = { PickedMedia(path, "image/jpeg", 4_096, width = 2048, height = 1536) }
        platform.nextPixels = { _, edge -> solid(edge, 0xFF3366) }

        val result = assertIs<StagingResult.Staged>(staging.stageVisual())
        val media = result.media
        assertEquals(AttachmentKind.IMAGE, media.kind)
        assertEquals("image/jpeg", media.mime)
        assertEquals(4_096L, media.size)
        assertEquals(path, media.path)
        assertEquals(path + MediaPaths.THUMB_SUFFIX, media.thumbPath)
        assertEquals(2048L, media.width)
        assertEquals(1536L, media.height)
        assertNull(media.durationMs)
        assertEquals(BlurHash.LENGTH, assertNotNull(media.blurhash).length)
    }

    @Test
    fun `a picked video keeps its duration and gets a poster thumbnail`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        val token = "tok-video"
        val path = platform.stage(token, ByteArray(200_000))
        platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(18_000))
        platform.nextPick = { PickedMedia(path, "video/mp4", 200_000, width = 1920, height = 1080, durationMs = 12_500) }
        platform.nextPixels = { _, edge -> solid(edge, 0x102030) }

        val media = assertIs<StagingResult.Staged>(staging.stageVisual()).media
        assertEquals(AttachmentKind.VIDEO, media.kind)
        assertEquals(12_500L, media.durationMs)
        assertEquals(path + MediaPaths.THUMB_SUFFIX, media.thumbPath)
        assertNotNull(media.blurhash)
    }

    /** A document has no pixels, so it must not pay for a decode that could only fail. */
    @Test
    fun `a document is staged with no thumbnail, no BlurHash and no pixel decode`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        val path = platform.stage("tok-doc", ByteArray(9_000))
        platform.nextDocument = { PickedMedia(path, "application/pdf", 9_000) }
        // nextPixels deliberately left null: reaching it would throw and fail this test.

        val media = assertIs<StagingResult.Staged>(staging.stageDocument()).media
        assertEquals(AttachmentKind.DOCUMENT, media.kind)
        assertNull(media.thumbPath)
        assertNull(media.blurhash)
        assertNull(media.width)
    }

    @Test
    fun `a dismissed picker stages nothing and says so`() = runTest {
        val platform = TestMediaPlatform()
        platform.nextPick = { null }
        platform.nextDocument = { null }
        assertEquals(StagingResult.Cancelled, MediaStaging(platform).stageVisual())
        assertEquals(StagingResult.Cancelled, MediaStaging(platform).stageDocument())
    }

    /**
     * The whole point of the client-side cap: refuse before the uplink is spent, and leave
     * nothing behind in a directory the OS will never reclaim.
     */
    @Test
    fun `an oversized video is refused with the cap and deletes both staged files`() = runTest {
        val platform = TestMediaPlatform()
        val token = "tok-huge"
        val path = platform.stage(token, ByteArray((MediaCaps.VIDEO_BYTES + 1).toInt()))
        val thumb = platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(1_000))
        platform.nextPick = { PickedMedia(path, "video/mp4", MediaCaps.VIDEO_BYTES + 1, 1920, 1080, 60_000) }

        val result = assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageVisual())
        assertEquals(AttachmentKind.VIDEO, result.kind)
        assertEquals(MediaCaps.VIDEO_BYTES, result.capBytes)
        assertEquals(MediaCaps.VIDEO_BYTES + 1, result.actualBytes)
        assertFalse(platform.exists(path), "the refused original must not survive in filesDir/outbox")
        assertFalse(platform.exists(thumb), "the refused thumbnail must not survive either")
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun `a source over its cap is too large on every capped path, with no file left to measure`() = runTest {
        val platform = TestMediaPlatform()
        val source = 37_400_000L // the 35.7 MB video, as its provider states it
        fun overCap(mime: String, token: String) =
            PickedMedia(java.io.File(platform.outboxDir(), "staged-$token").path, mime, source, overCap = true)

        platform.nextPick = { overCap("video/mp4", "pick") }
        val picked = assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageVisual(), "a single pick")
        assertEquals(StagingResult.TooLarge(AttachmentKind.VIDEO, MediaCaps.VIDEO_BYTES, source), picked)

        platform.nextPickBatch = { listOf(PickHandle("content://big")) }
        platform.nextStagePick = { _, _ -> overCap("video/mp4", "batch") }
        assertEquals(1, MediaStaging(platform).stageVisuals().leftOut, "a gallery pick counts it as left out")

        platform.nextStageInserted = { Inserted(picked = overCap("video/mp4", "paste"), format = SniffedFormat.MP4, transparent = false) }
        assertIs<StagingResult.TooLarge>(
            MediaStaging(platform).stageInserted(InsertedItem("content://big", "video/mp4", InsertSource.CLIPBOARD, content = null)),
            "a paste or a keyboard item",
        )

        platform.nextCapture = { path, _ -> File(path).writeBytes(ByteArray(8)).let { true } }
        platform.nextStageFile = { overCap("video/mp4", "camera") }
        assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageCapture(video = true), "a camera video")

        platform.nextDocument = { overCap("application/zip", "doc") }
        val document = assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageDocument(), "a document")
        assertEquals(AttachmentKind.DOCUMENT, document.kind)
    }

    /**
     * A 12 MB camera JPEG compresses to a few hundred kilobytes. The cap is checked on what
     * would actually be uploaded, so that photo sends — refusing it against the 10 MB image
     * cap up front would be a worse failure than the one the pre-check exists to prevent.
     */
    @Test
    fun `an image is judged on its compressed size, not the size the picker reported`() = runTest {
        val platform = TestMediaPlatform()
        val token = "tok-compressed"
        val path = platform.stage(token, ByteArray(400_000))
        platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(22_000))
        // The seam reports the *source* 12 MB; the file on disk is the compressed result.
        platform.nextPick = { PickedMedia(path, "image/jpeg", 12L * 1024 * 1024, 2048, 1536) }
        platform.nextPixels = { _, edge -> solid(edge, 0x808080) }

        val media = assertIs<StagingResult.Staged>(MediaStaging(platform).stageVisual()).media
        assertEquals(400_000L, media.size, "size must come from the staged file, not the picker's report")
    }

    @Test
    fun `a voice note is staged with the recorder's container and its measured duration`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        platform.testRecorder.bytes = ByteArray(64_000)
        platform.testRecorder.durationMs = 4_200

        val path = assertNotNull(staging.startVoice())
        assertTrue(path.startsWith(platform.outboxDir()), "a voice note must stage into filesDir/outbox")
        assertFalse(File(path).name.contains('.'), "the staged file carries no extension")

        val media = assertIs<StagingResult.Staged>(staging.stopVoice(path)).media
        assertEquals(AttachmentKind.VOICE, media.kind)
        assertEquals("audio/ogg", media.mime)
        assertEquals(4_200L, media.durationMs)
        assertEquals(64_000L, media.size)
        assertNull(media.thumbPath)
        assertNull(media.blurhash)
    }

    @Test
    fun `a recording that captured nothing stages nothing and leaves no file`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        platform.testRecorder.durationMs = null

        val path = assertNotNull(staging.startVoice())
        assertEquals(StagingResult.Cancelled, staging.stopVoice(path))
        assertFalse(platform.exists(path))
    }

    /**
     * The five-minute timer is the client's; 3 MB is the server's backstop. A recorder that
     * has stopped honouring its own timer is refused here rather than at the server, and
     * either way the partial file does not linger.
     */
    @Test
    fun `a voice note over the 3 MB backstop is refused and deleted`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        platform.testRecorder.bytes = ByteArray((MediaCaps.VOICE_BYTES + 1).toInt())
        platform.testRecorder.durationMs = 600_000

        val path = assertNotNull(staging.startVoice())
        val result = assertIs<StagingResult.TooLarge>(staging.stopVoice(path))
        assertEquals(AttachmentKind.VOICE, result.kind)
        assertEquals(MediaCaps.VOICE_BYTES, result.capBytes)
        assertFalse(platform.exists(path))
    }

    @Test
    fun `cancelling a recording deletes the partial file`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        val path = assertNotNull(staging.startVoice())
        assertTrue(platform.exists(path))
        staging.cancelVoice(path)
        assertFalse(platform.exists(path))
    }

    @Test
    fun `discarding a staged composer deletes both files`() = runTest {
        val platform = TestMediaPlatform()
        val staging = MediaStaging(platform)
        val token = "tok-discard"
        val path = platform.stage(token, ByteArray(1_000))
        val thumb = platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(500))
        platform.nextPick = { PickedMedia(path, "image/jpeg", 1_000, 100, 100) }
        platform.nextPixels = { _, edge -> solid(edge, 0x000000) }

        val media = assertIs<StagingResult.Staged>(staging.stageVisual()).media
        staging.discard(media)
        assertFalse(platform.exists(path))
        assertFalse(platform.exists(thumb))
    }

    /**
     * Two staged files must never collide. The token is minted per pick, not derived from the
     * message's `client_id` — which does not exist yet at capture time — so this is what stops
     * a second pick overwriting the first one's queued bytes.
     */
    @Test
    fun `each voice recording gets its own path`() = runTest {
        val staging = MediaStaging(TestMediaPlatform())
        val first = assertNotNull(staging.startVoice())
        // One recording at a time, as the platform's recorder allows.
        staging.cancelVoice(first)
        val second = assertNotNull(staging.startVoice())
        assertTrue(first != second, "two recordings staged to the same path: $first")
    }

    private fun solid(edge: Int, rgb: Int) = PixelGrid(edge, edge, IntArray(edge * edge) { 0xFF shl 24 or rgb })

    @Test
    fun `stageVisual strips a borderless hint the platform seam should never have set`() = runTest {
        val platform = TestMediaPlatform()
        val token = "tok-sticker-shaped"
        val path = platform.stage(token, ByteArray(4_096) { 1 })
        platform.stage(token + MediaPaths.THUMB_SUFFIX, ByteArray(2_000) { 2 })
        platform.nextPick = { PickedMedia(path, "image/png", 4_096, width = 300, height = 300, borderless = true) }
        platform.nextPixels = { _, edge -> solid(edge, 0x3366FF) }

        val media = assertIs<StagingResult.Staged>(MediaStaging(platform).stageVisual()).media
        assertFalse(media.borderless, "a gallery pick must never be staged frameless, even if the seam said so")
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun `a keyboard item cancelled while it copies deletes what it wrote`() = runTest {
        val platform = TestMediaPlatform()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var written: String? = null
        platform.nextStageInserted = {
            val path = platform.stage("tok-cancelled-insert", ByteArray(2_048))
            platform.stage("tok-cancelled-insert.t", ByteArray(64))
            written = path
            release.await()
            Inserted(PickedMedia(path, "image/png", 2_048, width = 10, height = 10), SniffedFormat.PNG, transparent = false)
        }
        val staging = MediaStaging(platform)
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            staging.stageInserted(InsertedItem("content://x", "image/png", InsertSource.KEYBOARD, content = null))
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeout(5_000) { while (written == null) kotlinx.coroutines.delay(5) }
        }
        job.cancel()
        release.complete(Unit)
        job.join()
        val path = requireNotNull(written)
        assertFalse(File(path).exists(), "the copy is deleted")
        assertFalse(File(path + MediaPaths.THUMB_SUFFIX).exists(), "and its thumbnail")
    }

    @Test
    fun `an over-cap source whose provider states no size is refused without a made-up size`() = runTest {
        val platform = TestMediaPlatform()
        fun unknown(mime: String, token: String) =
            PickedMedia(File(platform.outboxDir(), "staged-$token").path, mime, size = 0, overCap = true)

        platform.nextPick = { unknown("video/mp4", "video") }
        val video = assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageVisual())
        assertEquals(AttachmentKind.VIDEO, video.kind)
        assertEquals(null, video.actualBytes, "a video's size is not invented")

        platform.nextPick = { unknown("image/jpeg", "image") }
        assertEquals(null, assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageVisual()).actualBytes, "nor an image's")

        platform.nextDocument = { unknown("application/zip", "doc") }
        assertEquals(null, assertIs<StagingResult.TooLarge>(MediaStaging(platform).stageDocument()).actualBytes, "nor a document's")
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test
    fun `finish carries animated and borderless out of stageInserted unchanged`() = runTest {
        val platform = TestMediaPlatform()
        val token = "tok-inserted-sticker"
        val path = platform.stage(token, ByteArray(4_096) { 1 })
        val picked = PickedMedia(path, "image/webp", 4_096, width = 200, height = 200, animated = true, borderless = true)
        platform.nextStageInserted = { Inserted(picked = picked, format = SniffedFormat.WEBP, transparent = true) }

        val media = assertIs<StagingResult.Staged>(
            MediaStaging(platform).stageInserted(InsertedItem("content://x", "image/webp", InsertSource.KEYBOARD, content = null)),
        ).media
        assertTrue(media.animated, "stageInserted's animated flag must survive finish() unchanged")
        assertTrue(media.borderless, "stageInserted's borderless flag must survive finish() unchanged")
    }

    @Test
    fun `stageDocument strips a borderless hint the platform seam should never have set`() = runTest {
        val platform = TestMediaPlatform()
        val token = "tok-doc-sticker-shaped"
        val path = platform.stage(token, ByteArray(4_096) { 1 })
        platform.nextDocument = { PickedMedia(path, "image/png", 4_096, width = 300, height = 300, borderless = true) }

        val media = assertIs<StagingResult.Staged>(MediaStaging(platform).stageDocument()).media
        assertFalse(media.borderless, "a document-chip pick must never be staged frameless, even if the seam said so")
    }
}
