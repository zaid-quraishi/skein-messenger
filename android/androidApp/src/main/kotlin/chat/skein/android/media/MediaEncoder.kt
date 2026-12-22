package chat.skein.android.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import chat.skein.media.CappedCopy
import chat.skein.media.MediaCaps
import chat.skein.media.MediaScale
import chat.skein.media.TransparencyScan
import chat.skein.media.copyCapped
import chat.skein.media.scanTransparency
import chat.skein.platform.PickedMedia
import chat.skein.platform.PixelGrid
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

internal data class TransparencyProbe(val width: Int, val height: Int, val scan: TransparencyScan)

/**
 * Decode → orient → downscale → re-encode, plus the two things only Android can produce: a
 * video poster frame and a pixel grid.
 *
 * The server downscales and re-encodes every original again, and the duplication is the point.
 * This copy saves the user's uplink bytes on a metered connection — the difference between a 4
 * MB upload and a 400 KB one, on the phone doing the sending. The server's copy is the control,
 * because it is the only one that runs on data the server can vouch for. Removing either would
 * be a mistake for a completely different reason.
 */
internal object MediaEncoder {

    private const val TAG = "SkeinMedia"

    /**
     * The server rejects a thumbnail above this, so a thumbnail is never allowed to reach it.
     */
    private const val THUMB_HARD_MAX_BYTES = 64 * 1024

    private val THUMB_QUALITY_LADDER = intArrayOf(MediaScale.THUMB_QUALITY, 55, 40, 25)

    private const val JPEG = "image/jpeg"

    /**
     * The longest-edge bound that bounds nothing, for the original-quality path.
     *
     * A sentinel rather than a nullable `Int?` because both consumers already take an `Int`
     * and both are already total at this value — `sampleSize`'s loop cannot halve past it and
     * `fit` returns its input unchanged — so a null would buy two `?:` and a second reading of
     * "no bound" for the same behaviour.
     */
    private const val NO_DOWNSCALE = Int.MAX_VALUE

    /**
     * Stages an image: one sampled decode, one rotation, one downscale, one JPEG at quality 80,
     * plus a 512 px thumbnail taken from the same in-memory bitmap.
     *
     * Returns null if the bytes will not decode — a HEIC on a device too old to read one, a
     * truncated download. The caller reports that as a cancelled pick rather than inventing a
     * fourth outcome for a case that ends with the user tapping again; the log line is what
     * makes it diagnosable instead of invisible.
     */
    fun stageImage(resolver: ContentResolver, uri: Uri, path: String, thumbPath: String, originalQuality: Boolean = false): PickedMedia? {
        val maxEdge = if (originalQuality) NO_DOWNSCALE else MediaScale.ORIGINAL_MAX_EDGE
        val decoded = decodeSampled(resolver, uri, maxEdge) ?: run {
            Log.w(TAG, "image at $uri would not decode; nothing staged")
            return null
        }
        val oriented = orient(decoded, orientationOf(resolver, uri))
        val scaled = fitted(oriented, maxEdge)

        return try {
            write(scaled, MediaScale.ORIGINAL_QUALITY, path)
            writeThumb(scaled, thumbPath)
            PickedMedia(
                path = path,
                mime = JPEG,
                size = File(path).length(),
                width = scaled.width.toLong(),
                height = scaled.height.toLong(),
            )
        } finally {
            // `fitted`/`orient` return the input unchanged when nothing had to be done, so
            // recycling blindly could recycle a bitmap still referenced by `scaled`.
            if (scaled !== oriented) oriented.recycle()
            if (oriented !== decoded) decoded.recycle()
            scaled.recycle()
        }
    }

    /**
     * Stages a video: the bytes are copied through untouched — there is no client-side
     * transcode and there is not meant to be one — and only the poster frame and the metadata
     * are derived. This is the reason thumbnails are generated on the client at all: the server
     * has no ffmpeg and never will.
     */
    suspend fun stageVideo(resolver: ContentResolver, uri: Uri, path: String, thumbPath: String, mime: String): PickedMedia? {
        val copy = copyFromUri(resolver, uri, path, MediaCaps.VIDEO_BYTES) ?: return null
        if (copy is CappedCopy.OverCap) return overCap(resolver, uri, path, mime)
        var width: Long? = null
        var height: Long? = null
        var durationMs: Long? = null
        retriever(path) { retriever ->
            width = retriever.longTag(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            height = retriever.longTag(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            durationMs = retriever.longTag(MediaMetadataRetriever.METADATA_KEY_DURATION)
            // A quarter-turn in the rotation tag means the displayed frame is the transpose of
            // the coded one, and `width`/`height` are what the recipient's aspect box is built
            // from — so they must be the displayed pair, not the coded one.
            val rotation = retriever.longTag(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0L
            if (rotation % 180L != 0L) {
                val swap = width
                width = height
                height = swap
            }
            retriever.getFrameAtTime(0)?.let { frame ->
                val thumb = fitted(frame, MediaScale.THUMB_MAX_EDGE)
                runCatching { writeThumb(thumb, thumbPath) }
                if (thumb !== frame) thumb.recycle()
                frame.recycle()
            }
        }
        return PickedMedia(
            path = path,
            mime = mime,
            size = File(path).length(),
            width = width,
            height = height,
            durationMs = durationMs,
        )
    }

    /**
     * Documents are copied byte for byte: there is nothing to compress and nothing to inspect.
     * Capped at [MediaCaps.DOCUMENT_BYTES], the same reasoning and the same
     * [CappedCopy.OverCap] shape as [stageVideo]'s own doc comment.
     */
    suspend fun stageDocument(resolver: ContentResolver, uri: Uri, path: String, mime: String): PickedMedia? {
        val copy = copyFromUri(resolver, uri, path, MediaCaps.DOCUMENT_BYTES) ?: return null
        if (copy is CappedCopy.OverCap) return overCap(resolver, uri, path, mime)
        return PickedMedia(path = path, mime = mime, size = File(path).length(), name = displayName(resolver, uri))
    }

    /**
     * A source over its cap: the capped copy kept nothing, so this says so, with the source's
     * own size where its provider states it (the too-large notice's number), else 0: where the
     * copy stopped is a chunk past the cap and read as the cap itself. `MediaStaging.finish`
     * reports it as too large.
     */
    fun overCap(resolver: ContentResolver, uri: Uri, path: String, mime: String): PickedMedia =
        PickedMedia(path = path, mime = mime, size = sourceSize(resolver, uri) ?: 0L, overCap = true)

    /** `OpenableColumns.SIZE`, a metadata query: the provider's own byte count, or null. */
    private fun sourceSize(resolver: ContentResolver, uri: Uri): Long? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it > 0 } else null
        }
    }.getOrNull()

    /**
     * The sender's own name for the file — the one `ContentResolver.query` this repository
     * makes, and the only one it needs.
     *
     * `stageImage` and `stageVideo` do not call this and must not. `PickVisualMedia` hands back
     * a media item, whose `DISPLAY_NAME` is a gallery filename the camera or the downloader
     * minted rather than anything the sender chose — and `IMG_20260812_114233.jpg` printed
     * under its own thumbnail is noise, not information. A document arrives through SAF because
     * the user navigated to it and picked it by name, so the name is the one thing about it
     * they already know.
     */
    private fun displayName(resolver: ContentResolver, uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * `duration_ms` for a finalised recording, read from the container. Null when the file
     * holds nothing playable, which is what a recording stopped in its first few milliseconds
     * produces.
     */
    fun durationOf(path: String): Long? {
        var duration: Long? = null
        retriever(path) { duration = it.longTag(MediaMetadataRetriever.METADATA_KEY_DURATION) }
        return duration?.takeIf { it > 0 }
    }

    /**
     * A thumbnail for a file already staged elsewhere: the passthrough path copies its
     * original byte for byte and so never decodes it through [stageImage], but a bubble still
     * needs a small preview. Reads frame 0 with `BitmapFactory`, which decodes a GIF's or an
     * animated WebP's first frame as an ordinary still with no extra dependency — `coil-gif`
     * is playback only. False when the file will not decode at all, which the caller treats as
     * "no thumbnail".
     */
    fun thumbnailFromFile(path: String, thumbPath: String): Boolean = scanAndThumbnailFromFile(path, thumbPath) != null

    fun scanAndThumbnailFromFile(path: String, thumbPath: String): TransparencyScan? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = MediaScale.sampleSize(bounds.outWidth, bounds.outHeight, MediaScale.THUMB_MAX_EDGE)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(path, options) ?: return null
        return try {
            val scan = decoded.toPixelGrid().scanTransparency()
            writeThumb(decoded, thumbPath, transparent = scan.transparent)
            scan
        } finally {
            decoded.recycle()
        }
    }

    /**
     * The [InsertRoute.MAYBE_TRANSPARENT] arm's own decode: "one ≤512 px decode from the URI" —
     * before any copy, because whether this passes through at all is decided by its result.
     * Returns the image's real (unsampled) width and height alongside the same scan
     * [scanAndThumbnailFromFile] performs, so the caller never has to decode twice to learn
     * both. Null when the URI will not open or the bytes will not decode, which the caller
     * treats as "route as the still path" — safe, because that is exactly what happens to an
     * opaque PNG today.
     */
    fun probeTransparency(resolver: ContentResolver, uri: Uri): TransparencyProbe? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }.getOrNull()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = MediaScale.sampleSize(bounds.outWidth, bounds.outHeight, MediaScale.THUMB_MAX_EDGE)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } }
            .getOrNull() ?: return null
        return try {
            TransparencyProbe(bounds.outWidth, bounds.outHeight, decoded.toPixelGrid().scanTransparency())
        } finally {
            decoded.recycle()
        }
    }

    private fun Bitmap.toPixelGrid(): PixelGrid {
        val argb = IntArray(width * height)
        getPixels(argb, 0, width, 0, 0, width, height)
        return PixelGrid(width, height, argb)
    }

    /** The grid BlurHash's DCT runs over — the one operation `commonMain` cannot perform. */
    fun pixels(path: String, maxEdge: Int): PixelGrid {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = MediaScale.sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(path, options)
            ?: return PixelGrid(0, 0, IntArray(0))
        val grid = fitted(decoded, maxEdge)
        return try {
            val argb = IntArray(grid.width * grid.height)
            grid.getPixels(argb, 0, grid.width, 0, 0, grid.width, grid.height)
            PixelGrid(grid.width, grid.height, argb)
        } finally {
            if (grid !== decoded) decoded.recycle()
            grid.recycle()
        }
    }

    // --- internals ---------------------------------------------------------

    private fun decodeSampled(resolver: ContentResolver, uri: Uri, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
            .getOrNull()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            // Decode straight to roughly the target size. A 48 MP photo decoded at full
            // resolution is ~190 MB of ARGB_8888 and an OutOfMemoryError on the compose path
            // of a minSdk-24 device; sampled, it is a few megabytes.
            inSampleSize = MediaScale.sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } }
            .getOrNull()
    }

    private fun orientationOf(resolver: ContentResolver, uri: Uri): Int = runCatching {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    private fun orient(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)

            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)

            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)

            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)

            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)

            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }

            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun fitted(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val (width, height) = MediaScale.fit(bitmap.width, bitmap.height, maxEdge)
        if (width == bitmap.width && height == bitmap.height) return bitmap
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    /**
     * Writes the thumbnail, stepping quality down until it is under the server's ceiling.
     *
     * The ladder exists because 64 KB is a rejection threshold, not a target: a busy 512 px
     * frame at quality 70 can cross it, and discovering that as a `422` after the original has
     * already been uploaded is the one failure the client-side pre-checks are for. Two extra
     * encodes of a 512 px bitmap cost single-digit milliseconds.
     */
    private fun writeThumb(source: Bitmap, thumbPath: String, transparent: Boolean = false) {
        val thumb = fitted(source, MediaScale.THUMB_MAX_EDGE)
        val format = if (!transparent) {
            Bitmap.CompressFormat.JPEG
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        try {
            for (quality in THUMB_QUALITY_LADDER) {
                write(thumb, quality, thumbPath, format)
                if (File(thumbPath).length() <= THUMB_HARD_MAX_BYTES) return
            }
        } finally {
            if (thumb !== source) thumb.recycle()
        }
    }

    private fun write(bitmap: Bitmap, quality: Int, path: String, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG) {
        val file = File(path)
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { bitmap.compress(format, quality, it) }
    }

    private suspend fun copyFromUri(resolver: ContentResolver, uri: Uri, path: String, cap: Long): CappedCopy? = runCatching {
        resolver.openInputStream(uri)?.use { input -> copyCappedToFile(input, File(path), cap) }
    }.getOrElse {
        Log.w(TAG, "could not copy $uri: ${it.message}")
        null
    }

    /**
     * Copies [input] into [file], stopping the instant more than [cap] bytes have been written,
     * through a plain synchronous [FileOutputStream] this function opens AND closes itself
     * before returning.
     */
    suspend fun copyCappedToFile(input: InputStream, file: File, cap: Long): CappedCopy {
        file.parentFile?.mkdirs()
        val result = try {
            FileOutputStream(file).use { out -> copyCapped(input.toByteReadChannel(), cap) { buf, n -> out.write(buf, 0, n) } }
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        if (result is CappedCopy.OverCap) file.delete()
        return result
    }

    /**
     * `MediaMetadataRetriever` is `Closeable` only from API 29, so the release is explicit.
     */
    private inline fun retriever(path: String, block: (MediaMetadataRetriever) -> Unit) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            block(retriever)
        } catch (error: RuntimeException) {
            // setDataSource throws RuntimeException on anything it cannot parse, and a missing
            // poster frame must not stop a perfectly sendable video.
            Log.w(TAG, "no metadata for $path: ${error.message}")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun MediaMetadataRetriever.longTag(key: Int): Long? = extractMetadata(key)?.toLongOrNull()
}
