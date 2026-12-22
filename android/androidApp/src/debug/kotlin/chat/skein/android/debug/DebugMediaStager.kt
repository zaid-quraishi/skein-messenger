package chat.skein.android.debug

import android.content.ContentResolver
import android.net.Uri
import chat.skein.android.media.MediaEncoder
import chat.skein.data.AttachmentKind
import chat.skein.data.MediaPaths
import chat.skein.data.StagedMedia
import chat.skein.media.BlurHash
import chat.skein.media.MediaScale
import chat.skein.platform.MediaPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

internal object DebugMediaStager {

    suspend fun stage(resolver: ContentResolver, media: MediaPlatform, srcPath: String, kind: String, durationMs: Long?): StagedMedia =
        withContext(Dispatchers.IO) {
            val token = UUID.randomUUID().toString()
            val path = MediaPaths.staged(media, token)
            val thumbPath = MediaPaths.stagedThumb(media, token)

            when (kind) {
                AttachmentKind.IMAGE -> {
                    val picked = MediaEncoder.stageImage(resolver, Uri.fromFile(File(srcPath)), path, thumbPath)
                        ?: error("fixture at $srcPath would not decode")
                    val thumb = thumbPath.takeIf { File(it).length() > 0 }
                    // Mirrors MediaStaging.finish: a BlurHash failure degrades to null rather
                    // than aborting — the server's 422 is then the loud, attributable answer.
                    val blurhash = thumb?.let {
                        runCatching { BlurHash.encodeOrNull(media.pixels(it, MediaScale.BLURHASH_GRID_EDGE)) }.getOrNull()
                    }
                    StagedMedia(
                        kind = AttachmentKind.IMAGE,
                        mime = picked.mime,
                        size = picked.size,
                        path = path,
                        thumbPath = thumb,
                        width = picked.width,
                        height = picked.height,
                        blurhash = blurhash,
                    )
                }

                AttachmentKind.VOICE, AttachmentKind.DOCUMENT -> {
                    if (kind == AttachmentKind.VOICE) {
                        requireNotNull(durationMs) { "a voice fixture needs the duration_ms extra" }
                    }
                    copy(srcPath, path)
                    StagedMedia(
                        kind = kind,
                        mime = mimeFor(srcPath, kind),
                        size = File(path).length(),
                        path = path,
                        durationMs = durationMs.takeIf { kind == AttachmentKind.VOICE },
                    )
                }

                else -> error("unsupported kind '$kind' — the hook stages image, voice and document")
            }
        }

    /**
     * Extension-derived and provisional, like every MIME the client attaches: finfo on the
     * server is the trust boundary.
     */
    private fun mimeFor(path: String, kind: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "ogg" -> "audio/ogg"
        "m4a" -> "audio/mp4"
        "pdf" -> "application/pdf"
        else -> if (kind == AttachmentKind.VOICE) "audio/mp4" else "application/octet-stream"
    }

    private fun copy(src: String, dst: String) {
        val out = File(dst)
        out.parentFile?.mkdirs()
        File(src).inputStream().use { input -> out.outputStream().use { input.copyTo(it) } }
    }
}
