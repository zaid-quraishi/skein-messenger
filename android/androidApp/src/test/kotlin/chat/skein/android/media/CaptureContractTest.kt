package chat.skein.android.media

import android.app.Application
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import chat.skein.media.MediaCaps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CaptureContractTest {

    private val context get() = RuntimeEnvironment.getApplication()

    /** What [captureUri] gives for `filesDir/outbox/[name]`, spelled out. */
    private fun outboxUri(name: String): Uri = Uri.parse("content://${context.packageName}.media/outbox/$name")

    @Test
    fun `the photo intent writes to the URI it is given`() {
        val uri = outboxUri("capture-a.jpg")
        val intent = ActivityResultContracts.TakePicture().createIntent(context, uri)
        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
        @Suppress("DEPRECATION")
        assertEquals(uri, intent.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT))
    }

    @Test
    fun `the video intent writes to the URI it is given and carries the byte cap`() {
        val uri = outboxUri("capture-b.mp4")
        val intent = CaptureVideoCapped().createIntent(context, uri)
        assertEquals(MediaStore.ACTION_VIDEO_CAPTURE, intent.action)
        assertEquals(MediaCaps.VIDEO_BYTES, intent.getLongExtra(MediaStore.EXTRA_SIZE_LIMIT, -1L))
        @Suppress("DEPRECATION")
        assertEquals(uri, intent.getParcelableExtra<Uri>(MediaStore.EXTRA_OUTPUT))
    }

    /** The real `FileProvider` over the merged manifest's `media_paths.xml`. */
    @Test
    fun `an outbox file's capture URI is under the media authority`() {
        assumeTrue("FileProvider matches roots by '/'", File.separatorChar == '/')
        val file = File(File(context.filesDir, "outbox").also { it.mkdirs() }, "capture-c.jpg")
        val uri = captureUri(context, file)
        assertEquals(outboxUri("capture-c.jpg"), uri)
        assertTrue(uri.path.orEmpty().endsWith("/outbox/capture-c.jpg"))
    }
}
