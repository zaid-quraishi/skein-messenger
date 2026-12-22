package chat.skein.android.media

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import chat.skein.data.MediaPaths
import chat.skein.media.CappedCopy
import chat.skein.media.ImageSniff
import chat.skein.media.InsertRoute
import chat.skein.media.InsertSource
import chat.skein.media.MediaCaps
import chat.skein.media.MediaScale
import chat.skein.media.SniffResult
import chat.skein.media.SniffedFormat
import chat.skein.media.borderlessFor
import chat.skein.media.bytes
import chat.skein.media.gifFrameCount
import chat.skein.media.insertUriAllowed
import chat.skein.media.route
import chat.skein.media.webpFrameCount
import chat.skein.platform.ArchiveEntry
import chat.skein.platform.AudioPlayer
import chat.skein.platform.Claimed
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.MediaPlatform
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.PixelGrid
import chat.skein.platform.TrustedExcursions
import chat.skein.platform.VoiceRecorder
import io.ktor.util.cio.readChannel
import io.ktor.util.cio.writeChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.copyAndClose
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** [MediaPlatform] on Android: files and capture. */
class AndroidMediaPlatform(
    private val application: Application,
    /**
     * Every Activity this seam starts — a picker, a viewer, a share sheet, the maps app — is a
     * trusted excursion for the app lock.
     */
    private val excursions: TrustedExcursions = TrustedExcursions(),
) : MediaPlatform {

    /**
     * This app's own content-provider authorities, [claim]'s confused-deputy guard refuses a
     * keyboard/clipboard/drag `Uri` naming. The one `FileProvider` this app declares —
     * [launch]'s own `"${'$'}{application.packageName}.media"` — covers every path it serves
     * (`media/`, `outbox/`, `export/`, the manifest's own `<meta-data>`), so this is the whole
     * set, not merely a representative sample.
     */
    private val ownAuthorities = setOf("${application.packageName}.media")

    /**
     * `filesDir/outbox`. Created eagerly on first access rather than lazily inside [sink],
     * because the boot sweep lists it before anything has written to it.
     */
    override fun outboxDir(): String = dir(File(application.filesDir, "outbox"))

    /** `cacheDir/media`. Everything under it is re-fetchable, by construction. */
    override fun cacheDir(): String = dir(File(application.cacheDir, "media"))

    override suspend fun size(path: String): Long = withContext(Dispatchers.IO) { File(path).length() }

    /**
     * Not `suspend`, and not an accident: Ktor's `ChannelProvider` takes a plain factory, so
     * the upload can open the file lazily at the moment the body is written rather than
     * holding a descriptor open across a request that may never send one. `readChannel()` does
     * the actual reading on its own dispatcher.
     */
    override fun source(path: String): ByteReadChannel = File(path).readChannel()

    override suspend fun sink(path: String, from: ByteReadChannel) {
        withContext(Dispatchers.IO) {
            val file = File(path)
            file.parentFile?.mkdirs()
            from.copyAndClose(file.writeChannel())
        }
    }

    override suspend fun delete(path: String) {
        withContext(Dispatchers.IO) { File(path).delete() }
    }

    override suspend fun move(from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        val target = File(to)
        target.parentFile?.mkdirs()
        // `filesDir` and `cacheDir` share a filesystem, so this is a rename — no copy, and a
        // 25 MB video is never read a second time to be put away.
        File(from).renameTo(target)
    }

    override suspend fun list(dir: String): List<String> = withContext(Dispatchers.IO) {
        File(dir).listFiles()?.filter { it.isFile }?.map { it.absolutePath }.orEmpty()
    }

    /**
     * The activity-result registry, attached and detached by `MainActivity`.
     *
     * Held here rather than passed through the constructor because this object is
     * application-scoped and every Activity it will ever launch a picker from is not — the
     * same shape, and for the same reason, as [chat.skein.android.AndroidStartupReporter].
     * Nothing here retains an Activity: the bridge holds only the launchers, and only between
     * `onCreate` and `onDestroy`.
     */
    val pickers = ActivityMediaPickers(excursions)

    /**
     * One entry point for images and video: `PickVisualMedia` covers both, so the kind is
     * decided by the MIME type the resolver reports, exactly as
     * [chat.skein.media.MediaCaps.kindFor] expects. A picked file is copied — or, for an image,
     * decoded and re-encoded — into `filesDir/outbox` immediately: the content URI grant does
     * not survive a process restart, and the outbox's promise is that a message shown as
     * pending will be sent.
     */
    override suspend fun pickImage(originalQuality: Boolean, passthrough: Boolean): PickedMedia? {
        val uri = pickers.pickVisual() ?: return null
        return withContext(Dispatchers.IO) {
            val resolver = application.contentResolver
            if (!passthrough) {
                return@withContext stageStillOrVideo(resolver, uri, originalQuality)
            }
            val head = readHead(resolver, uri) ?: return@withContext null
            stageByRoute(resolver, uri, head, originalQuality, allowBorderless = false, fallbackUnsupported = true)
        }
    }

    override suspend fun pickVisualBatch(max: Int): List<PickHandle> = pickers.pickVisuals().map { PickHandle(it.toString()) }

    /**
     * One of a multi-pick, through [pickImage]'s passthrough routing, so a GIF stays animated.
     */
    override suspend fun stagePick(handle: PickHandle, originalQuality: Boolean): PickedMedia? = withContext(Dispatchers.IO) {
        val uri = Uri.parse(handle.uri)
        val resolver = application.contentResolver
        val head = readHead(resolver, uri) ?: return@withContext null
        stageByRoute(resolver, uri, head, originalQuality, allowBorderless = false, fallbackUnsupported = true)
    }

    override suspend fun capturePhoto(path: String): Boolean = pickers.capture(outputUri(path), video = false)

    override suspend fun captureVideo(path: String): Boolean = pickers.capture(outputUri(path), video = true)

    private fun outputUri(path: String): Uri = File(path).also { it.parentFile?.mkdirs() }.let { captureUri(application, it) }

    /**
     * A capture, staged by its path through [pickImage]'s own routing: the FileProvider URI
     * gives the resolver the file's type from its extension, and the result is a new staged
     * file, so the caller may delete the capture.
     */
    override suspend fun stageFile(path: String, originalQuality: Boolean): PickedMedia? = withContext(Dispatchers.IO) {
        val uri = captureUri(application, File(path))
        val resolver = application.contentResolver
        val head = readHead(resolver, uri) ?: return@withContext null
        stageByRoute(resolver, uri, head, originalQuality, allowBorderless = false, fallbackUnsupported = true)
    }

    private suspend fun stageByRoute(
        resolver: ContentResolver,
        uri: Uri,
        head: ByteArray,
        originalQuality: Boolean,
        allowBorderless: Boolean,
        fallbackUnsupported: Boolean,
    ): PickedMedia? {
        val sniff = ImageSniff.of(head)
        return when (sniff.route()) {
            InsertRoute.VIDEO -> stageStillOrVideo(resolver, uri, originalQuality)
            InsertRoute.UNSUPPORTED -> if (fallbackUnsupported) stageStillOrVideo(resolver, uri, originalQuality) else null
            else -> stageImageRoute(resolver, uri, sniff, originalQuality, allowBorderless)
        }
    }

    private suspend fun stageImageRoute(
        resolver: ContentResolver,
        uri: Uri,
        sniff: SniffResult,
        originalQuality: Boolean,
        allowBorderless: Boolean,
    ): PickedMedia? = when (sniff.route()) {
        InsertRoute.ANIMATED -> {
            val mime = if (sniff.format == SniffedFormat.GIF) "image/gif" else "image/webp"
            stagePassthrough(
                resolver,
                uri,
                mime,
                sniff.canvasWidth,
                sniff.canvasHeight,
                animated = true,
                allowBorderless = allowBorderless,
            )
                ?: stageStillOrVideo(resolver, uri, originalQuality)
        }

        InsertRoute.MAYBE_TRANSPARENT -> {
            val probe = MediaEncoder.probeTransparency(resolver, uri)
            if (probe == null || !probe.scan.transparent) {
                stageStillOrVideo(resolver, uri, originalQuality)
            } else {
                val mime = if (sniff.format == SniffedFormat.PNG) "image/png" else "image/webp"
                stagePassthrough(resolver, uri, mime, probe.width, probe.height, animated = false, allowBorderless = allowBorderless)
                    ?: stageStillOrVideo(resolver, uri, originalQuality)
            }
        }

        else -> stageStillOrVideo(resolver, uri, originalQuality)
    }

    /**
     * The original copied byte for byte, capped at the image limit: over the cap, this returns
     * null and deletes its partial, and the caller falls back to the still path while the URI
     * grant is still held — the fallback happens inside the same staging call, never a second
     * round trip to the picker or the keyboard.
     *
     * The thumbnail AND the frameless hint come off the now-staged file's frame 0 through
     * [MediaEncoder.scanAndThumbnailFromFile] — one decode, not two, and the same scan for
     * both.
     */
    private suspend fun stagePassthrough(
        resolver: ContentResolver,
        uri: Uri,
        mime: String,
        width: Int?,
        height: Int?,
        animated: Boolean,
        allowBorderless: Boolean,
    ): PickedMedia? {
        val token = UUID.randomUUID().toString()
        val path = MediaPaths.staged(this@AndroidMediaPlatform, token)
        val thumbPath = MediaPaths.stagedThumb(this@AndroidMediaPlatform, token)
        val file = File(path)
        file.parentFile?.mkdirs()
        val input = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: return null
        // `MediaEncoder.copyCappedToFile` — not `copyCapped` straight over
        // `file.writeChannel()` — closes its own `FileOutputStream` synchronously before
        // returning and deletes the file itself on `OverCap`.
        val copy = input.use { stream -> MediaEncoder.copyCappedToFile(stream, file, MediaCaps.IMAGE_BYTES) }
        if (copy is CappedCopy.OverCap) return MediaEncoder.overCap(resolver, uri, path, mime)
        if (copy.bytes() <= 0) {
            file.delete()
            return null
        }
        // `MediaStaging.finish` re-derives the thumbnail path from `picked.path` itself and
        // asks `media.size(it) > 0` (`AndroidMediaPlatform.size` on a missing file is 0, not a
        // throw) — so a failed decode here needs no signal back on [PickedMedia]; it is
        // already "no thumbnail" the instant nothing was written to [thumbPath].
        val scan = runCatching { MediaEncoder.scanAndThumbnailFromFile(path, thumbPath) }.getOrNull()
        return PickedMedia(
            path = path,
            mime = mime,
            size = copy.bytes(),
            width = width?.toLong(),
            height = height?.toLong(),
            // [ImageSniff] marks every GIF (and every animated-flagged WebP) `animated` from
            // its HEADER alone — cheap, and correct for ROUTING, but a one-frame GIF is a
            // perfectly ordinary file to send. The server counts frames on ingest and stores
            // `image`, not `gif`, for one, so recounting here off the now-staged file's own
            // bytes keeps this device's local placeholder — the chat-list preview, the draft
            // label — from disagreeing with what the acknowledgement overwrites it with a
            // moment later.
            animated = animated && realFrameCount(file, mime) >= 2,
            // `borderlessFor` is pure `commonMain`. `scan` is null only when the frame-0
            // decode itself failed, which cannot be sticker-shaped by definition.
            borderless = allowBorderless && scan != null && borderlessFor(scan, width ?: 0, height ?: 0),
        )
    }

    private fun realFrameCount(file: File, mime: String): Int {
        val bytes = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
        return if (mime == "image/gif") gifFrameCount(bytes) else webpFrameCount(bytes)
    }

    private suspend fun stageStillOrVideo(resolver: ContentResolver, uri: Uri, originalQuality: Boolean): PickedMedia? {
        val token = UUID.randomUUID().toString()
        val path = MediaPaths.staged(this@AndroidMediaPlatform, token)
        val thumbPath = MediaPaths.stagedThumb(this@AndroidMediaPlatform, token)
        val mime = resolver.getType(uri) ?: DEFAULT_MIME
        return if (mime.startsWith("video/")) {
            MediaEncoder.stageVideo(resolver, uri, path, thumbPath, mime)
        } else {
            MediaEncoder.stageImage(resolver, uri, path, thumbPath, originalQuality)
        }
    }

    /**
     * The head [ImageSniff] routes on — up to 32 bytes, read once and never the declared type.
     * Null when the URI will not open or offers nothing, which every caller treats as "route as
     * unsupported".
     */
    private fun readHead(resolver: ContentResolver, uri: Uri): ByteArray? = runCatching {
        resolver.openInputStream(uri)?.use { stream ->
            val buffer = ByteArray(HEAD_BYTES)
            var total = 0
            while (total < HEAD_BYTES) {
                val read = stream.read(buffer, total, HEAD_BYTES - total)
                if (read <= 0) break
                total += read
            }
            if (total == 0) null else buffer.copyOf(total)
        }
    }.getOrNull()

    override val receivesContent: Boolean = true

    @OptIn(ExperimentalFoundationApi::class)
    override fun claim(content: TransferableContent): Claimed {
        val clipData = content.clipEntry.clipData
        val check = check(clipData)
        val (pickedIndex, declaredType) = check.pick ?: run {
            val anyUri = (0 until clipData.itemCount).any { clipData.getItemAt(it).uri != null }
            if (anyUri) Log.i(INSERT_TAG, refusalLine(clipData, content.source.toString(), check.providerType))
            return Claimed(remaining = content, items = emptyList())
        }
        val picked = clipData.getItemAt(pickedIndex)

        val source = when (content.source) {
            TransferableContent.Source.Keyboard -> InsertSource.KEYBOARD
            TransferableContent.Source.DragAndDrop -> InsertSource.DRAG
            else -> InsertSource.CLIPBOARD
        }
        return Claimed(
            remaining = content.consume { item -> item === picked },
            items = listOf(InsertedItem(picked.uri.toString(), declaredType, source, content)),
        )
    }

    /**
     * What a refused paste or drop was, for the device's log: the declared types, the length
     * of the clip's label, the provider type [claimable] was given if it asked
     * ([providerType]), and each item's shape: the scheme and, for a content provider only,
     * its authority, the text's scheme or "plain" and its length, whether it carries HTML or
     * an intent.
     *
     * Shape, never content: the line logged the text before its first link and the label, both
     * set by whoever made the clip. And no call to another process: the provider's type was
     * asked once, by [claimable], and every item was asked again here, on the main thread.
     */
    internal fun refusalLine(clipData: ClipData, source: String, providerType: String? = null): String {
        val types = (0 until clipData.description.mimeTypeCount).map { clipData.description.getMimeType(it) }
        val label = clipData.description.label?.length
        val items = (0 until clipData.itemCount).map { describeItem(clipData.getItemAt(it)) }
        return "insert not claimed: types=$types label=$label provider=$providerType items=${clipData.itemCount} $items source=$source"
    }

    /**
     * An item's shape for the refusal log: never the URI, the text or any part of it. The
     * authority only for a content provider, whose authority names the app that made the clip:
     * any other URI's authority is its user info and host, a web link's password or a share's
     * login, so it is logged as `-`.
     */
    private fun describeItem(item: ClipData.Item): String {
        val uri = item.uri
        val authority = uri?.authority?.takeIf { uri.scheme.equals(ContentResolver.SCHEME_CONTENT, ignoreCase = true) } ?: "-"
        val textShape = item.text?.toString()?.let { t -> "${SCHEME_PREFIX.find(t)?.value ?: "plain"}:${t.length}" }
        val rest = "html=${item.htmlText != null} intent=${item.intent != null}"
        return "{scheme=${uri?.scheme} authority=$authority text=$textShape $rest}"
    }

    /**
     * The item [claim] takes from [clipData], and its media type: the first item whose `Uri`
     * may be read ([insertUriAllowed]), when the clip is an image or a video.
     *
     * A clip that declares neither is asked of the item's provider: Chrome's "Copy image", and
     * any clip made with `ClipData.newRawUri` or before its provider could type the file,
     * declares only `text/uri-list`, so a pasted image was handed back as text and Paste did
     * nothing, where the same image from the keyboard arrived. `getType` is metadata; the
     * bytes are still read only by [stageInserted], once this has said yes.
     */
    internal fun claimable(clipData: ClipData): Pair<Int, String>? = check(clipData).pick

    /**
     * [claimable]'s decision, and the provider type it asked for on the way, which the refusal
     * log reuses.
     */
    internal class ClaimCheck(val pick: Pair<Int, String>?, val providerType: String?)

    internal fun check(clipData: ClipData): ClaimCheck {
        val index = firstClaimableItemIndex(clipData.itemCount) { i ->
            clipData.getItemAt(i).uri?.let { insertUriAllowed(it.toString(), ownAuthorities) } == true
        } ?: return ClaimCheck(null, null)
        val description = clipData.description
        // Clip-level, not item-level: "is anything here an image or a video" needs no index
        // into a type set that may not have one entry per item.
        return when {
            description.hasMimeType("image/*") -> ClaimCheck(index to "image/*", null)

            description.hasMimeType("video/*") -> ClaimCheck(index to "video/*", null)

            else -> {
                val provided = runCatching { application.contentResolver.getType(clipData.getItemAt(index).uri) }.getOrNull()
                ClaimCheck(mediaFamily(provided)?.let { index to it }, provided)
            }
        }
    }

    override suspend fun stageInserted(item: InsertedItem): Inserted? = withContext(Dispatchers.IO) {
        val uri = runCatching { item.uri.toUri() }.getOrNull() ?: return@withContext null
        val resolver = application.contentResolver
        val head = readHead(resolver, uri) ?: return@withContext null
        val sniff = ImageSniff.of(head)
        val picked = stageByRoute(resolver, uri, head, originalQuality = false, allowBorderless = true, fallbackUnsupported = false)
            ?: return@withContext null
        // A still PNG/WebP only ever reaches `stagePassthrough` when `probeTransparency` found
        // a transparent pixel (`stageImageRoute`'s MAYBE_TRANSPARENT arm) — an opaque one
        // takes the still-JPEG path and is never `image/png`/`image/webp` here. So this is
        // exact without a third decode: `mime` plus "not animated" already encodes the fact.
        val transparent = !picked.animated && (picked.mime == "image/png" || picked.mime == "image/webp")
        Inserted(picked = picked, format = sniff.format, transparent = transparent)
    }

    override suspend fun pickDocument(): PickedMedia? {
        val uri = pickers.pickDocument() ?: return null
        return withContext(Dispatchers.IO) {
            val resolver = application.contentResolver
            val head = readHead(resolver, uri)
            val sniff = head?.let { ImageSniff.of(it) }
            if (sniff != null && sniff.route() in IMAGE_ROUTES) {
                stageImageRoute(resolver, uri, sniff, originalQuality = false, allowBorderless = false)?.let { return@withContext it }
            }
            val path = MediaPaths.staged(this@AndroidMediaPlatform, UUID.randomUUID().toString())
            MediaEncoder.stageDocument(resolver, uri, path, resolver.getType(uri) ?: DEFAULT_MIME)
        }
    }

    override val recorder: VoiceRecorder by lazy { AndroidVoiceRecorder(pickers) }

    override suspend fun ensureAudioPermission(): Boolean = pickers.ensureAudioPermission()

    override suspend fun ensureCameraPermission(): Boolean = pickers.ensureCameraPermission()

    override suspend fun pixels(path: String, maxEdge: Int): PixelGrid = withContext(Dispatchers.IO) { MediaEncoder.pixels(path, maxEdge) }

    /**
     * Three lines of `BitmapFactory`, which is the whole of the case against an image loader
     * here — see [MediaPlatform.image]. `inSampleSize` is what keeps the viewer's decode of a
     * 2048-px original off the heap of a minSdk-24 device, and it is the same arithmetic the
     * staging pipeline already uses.
     */
    override suspend fun image(path: String, maxEdge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        val options = BitmapFactory.Options().apply {
            inSampleSize = MediaScale.sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        runCatching { BitmapFactory.decodeFile(path, options)?.asImageBitmap() }.getOrNull()
    }

    override suspend fun openExternally(path: String, mime: String): Boolean = launch(path) { uri ->
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    override suspend fun share(path: String, mime: String): Boolean = launch(path) { uri ->
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
            null,
        )
    }

    /**
     * Text to the system share sheet — the invite link, today.
     *
     * Nothing here goes through [launch]: there is no file, so there is no `FileProvider`, no
     * `content://` URI and no read grant to hand across the process boundary. `ACTION_SEND`
     * with `text/plain` and `EXTRA_TEXT` is the whole of it, which is exactly why this is a
     * separate seam method rather than a `mime` argument on the file share.
     */
    override suspend fun shareText(text: String): Boolean = runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        excursions.around { application.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        true
    }.getOrDefault(false)

    override suspend fun openAppSettings(): Boolean = runCatching {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", application.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        excursions.around { application.startActivity(intent) }
        true
    }.getOrDefault(false)

    /**
     * The `geo:` hand-off: the platform's own maps app, no tile vendor, no key, no third-party
     * request until the user chooses one. The label rides in the `q=` query, quoted per the geo
     * URI convention so a place name with spaces survives.
     */
    override suspend fun openLocation(lat: Double, lng: Double, label: String?): Boolean = runCatching {
        val query = if (label.isNullOrBlank()) "$lat,$lng" else "$lat,$lng(${Uri.encode(label)})"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lng?q=$query"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        excursions.around { application.startActivity(intent) }
        true
    }.getOrDefault(false)

    /**
     * Last known COARSE position for sending one's own location. `getLastKnownLocation` and
     * not a live fix: a chat message wants "roughly where I am", the last fix is milliseconds
     * to read with no wake of the radios, and a user standing somewhere new enough for the
     * cache to be wrong is one map-app tap from seeing it themselves. Null — no provider, no
     * fix yet, permission revoked mid-flight — surfaces as the composer's refusal line, never
     * a crash.
     */
    override suspend fun currentLocation(): Pair<Double, Double>? = runCatching {
        /*
         * The grant is asked for rather than inferred from a caught SecurityException, and the
         * reason is not lint: a user who declined the prompt [ensureLocationPermission] raised
         * is an ordinary outcome of this flow, not an exceptional one, and deciding it by
         * exception makes the common path the throwing path.
         */
        if (ContextCompat.checkSelfPermission(application, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching null
        }
        val manager = application.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        manager.getProviders(true)
            .firstNotNullOfOrNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            ?.let { it.latitude to it.longitude }
    }.getOrNull()

    override suspend fun ensureLocationPermission(): Boolean = pickers.ensureLocationPermission()

    /**
     * The conversation export's archive, and the whole of the new platform code this feature
     * needed.
     */
    override suspend fun archive(path: String, entries: List<ArchiveEntry>): Boolean = withContext(Dispatchers.IO) {
        val target = File(path)
        target.parentFile?.mkdirs()
        runCatching {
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
            // A half-written archive must never be offered as a complete one.
            target.delete()
            false
        }
    }

    override val player: AudioPlayer by lazy { AndroidAudioPlayer() }

    /**
     * A `content://` URI through [FileProvider], never a `file://` one: passing a file URI
     * across a process boundary has thrown `FileUriExposedException` since API 24, which is
     * this app's minimum, so the provider is the only way the OS player can read a file that
     * lives in our own `cacheDir`.
     *
     * `FLAG_ACTIVITY_NEW_TASK` because the Application context has no task of its own to start
     * an Activity in — the alternative is threading an Activity through the seam, which would
     * re-introduce exactly the lifetime problem [pickers] exists to avoid.
     */
    private suspend fun launch(path: String, build: (android.net.Uri) -> Intent): Boolean = withContext(Dispatchers.IO) {
        val file = File(path)
        if (!file.exists()) return@withContext false
        runCatching {
            val uri = FileProvider.getUriForFile(application, "${application.packageName}.media", file)
            excursions.around { application.startActivity(build(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            true
        }.getOrDefault(false)
    }

    private fun dir(file: File): String {
        file.mkdirs()
        return file.absolutePath
    }

    private companion object {
        /** What SAF reports for a file whose type the provider does not know. */
        const val DEFAULT_MIME = "application/octet-stream"

        const val HEAD_BYTES = 32

        val IMAGE_ROUTES = setOf(InsertRoute.STILL, InsertRoute.ANIMATED, InsertRoute.MAYBE_TRANSPARENT)
    }
}

/**
 * [AndroidMediaPlatform.claim]'s pure item-selection rule: the first of [itemCount] items for
 * which [hasUri] is true. This is deliberately bounded only by [itemCount] — the real item list
 * — and never indexes into `ClipDescription`'s declared-type set, which is a distinct set of
 * MIME strings, not one entry per item, and is frequently shorter than [itemCount]. `internal`
 * rather than `private` so a plain JVM test (`androidApp/src/test`, no
 * `ClipData`/`ClipDescription` instance needed) can assert this rule directly, the same "same
 * module, no Robolectric" pattern `MediaEncoder.copyCappedToFile` already uses.
 */
internal fun firstClaimableItemIndex(itemCount: Int, hasUri: (index: Int) -> Boolean): Int? {
    for (index in 0 until itemCount) if (hasUri(index)) return index
    return null
}

private const val INSERT_TAG = "SkeinInsert"

/**
 * A scheme at the very start of a pasted text, the only part of it the refusal log shows.
 */
private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]{0,15}(?=://)")

/**
 * A provider's type as the family [AndroidMediaPlatform.claim] takes, any image or any video,
 * or null.
 */
internal fun mediaFamily(type: String?): String? = when {
    type == null -> null
    type.startsWith("image/", ignoreCase = true) -> "image/*"
    type.startsWith("video/", ignoreCase = true) -> "video/*"
    else -> null
}
