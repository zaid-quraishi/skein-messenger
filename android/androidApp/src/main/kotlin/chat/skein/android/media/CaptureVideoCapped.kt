package chat.skein.android.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import chat.skein.media.MediaCaps
import java.io.File

/**
 * The video capture contract with the server's video byte cap, so a recording can never be too
 * large to send.
 */
class CaptureVideoCapped : ActivityResultContracts.CaptureVideo() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).putExtra(MediaStore.EXTRA_SIZE_LIMIT, MediaCaps.VIDEO_BYTES)
}

/**
 * The URI the camera app writes a capture through: this app's media `FileProvider`, over a
 * file in `filesDir/outbox/`, which `media_paths.xml` already names, so no new directory
 * becomes addressable. Android grants the camera write access to it with the capture intent.
 */
fun captureUri(context: Context, file: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.media", file)
