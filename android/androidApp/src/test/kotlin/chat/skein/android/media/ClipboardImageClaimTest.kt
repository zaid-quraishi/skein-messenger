package chat.skein.android.media

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ClipboardImageClaimTest {

    /**
     * A provider that types its files and serves nothing else, as Chrome's image provider does
     * here.
     */
    class TypedFiles : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = when {
            uri.path.orEmpty().endsWith(".png") -> "image/png"
            uri.path.orEmpty().endsWith(".mp4") -> "video/mp4"
            else -> "text/plain"
        }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    /** A provider that counts its `getType` calls: each is a call to another process. */
    class CountingFiles : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String {
            typeCalls++
            return "application/pdf"
        }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

        companion object {
            var typeCalls = 0
        }
    }

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun register() {
        Robolectric.setupContentProvider(TypedFiles::class.java, CHROME)
        Robolectric.setupContentProvider(CountingFiles::class.java, DOCS)
        CountingFiles.typeCalls = 0
    }

    private fun pasted(clip: ClipData) = AndroidMediaPlatform(app).claimable(clip)

    private fun uriList(path: String) =
        ClipData("image", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST), ClipData.Item(Uri.parse("content://$CHROME/$path")))

    @Test
    fun `Chrome's Copy image, declared only as a URI list, is claimed as an image`() {
        assertEquals(0 to "image/*", pasted(uriList("images/copied.png")))
    }

    @Test
    fun `a copied video is claimed as a video`() {
        assertEquals(0 to "video/*", pasted(uriList("videos/clip.mp4")))
    }

    @Test
    fun `a URI its provider types as text is not claimed, as before`() {
        assertNull(pasted(uriList("notes/readme.txt")))
    }

    @Test
    fun `a clip that declares an image is claimed without asking the provider`() {
        val clip = ClipData("image", arrayOf("image/png"), ClipData.Item(Uri.parse("content://elsewhere.provider/x")))
        assertEquals(0 to "image/*", pasted(clip))
    }

    @Test
    fun `a refused clip is logged by its label and each item's shape, never its content`() {
        val echo = ClipData("host clipboard", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN), ClipData.Item(""))
        val secret = ClipData("image", arrayOf("image/png"), ClipData.Item(Uri.parse("content://$CHROME/images/private-name.png")))
        secret.addItem(ClipData.Item("https://bank.example/secret-token"))
        val platform = AndroidMediaPlatform(app)

        val line = platform.refusalLine(echo, "Clipboard")
        assertTrue(line, line.contains("label=14"))
        assertTrue(line, line.contains("text=plain:0"))

        val shaped = platform.refusalLine(secret, "Clipboard")
        assertTrue(shaped, shaped.contains("scheme=content authority=$CHROME"))
        assertTrue(shaped, shaped.contains("text=https:33"))
        assertFalse("never the URI's path: $shaped", shaped.contains("private-name"))
        assertFalse("never the text: $shaped", shaped.contains("secret-token"))
    }

    @Test
    fun `a refusal line carries no text and no label`() {
        val platform = AndroidMediaPlatform(app)
        val paid = platform.refusalLine(ClipData.newPlainText("plain text", "My PIN is 4431, pay at https://bank.example/x"), "Clipboard")
        listOf("4431", "My PIN", "pay at", "bank.example").forEach { assertFalse("$it in: $paid", paid.contains(it)) }
        assertTrue(paid, paid.contains("text=plain:45"))

        val labelled = platform.refusalLine(ClipData.newPlainText("secret label text", "x"), "Clipboard")
        assertFalse(labelled, labelled.contains("secret label text"))
    }

    @Test
    fun `a refused link or share logs its scheme and never its login or host`() {
        val platform = AndroidMediaPlatform(app)
        val link = ClipData.newRawUri("link", Uri.parse("https://alice:hunter2@intranet.example/report?t=1"))
        val share =
            ClipData("share", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST), ClipData.Item(Uri.parse("smb://bob:pw@nas.home/share/x.pdf")))

        assertNull(platform.claimable(link))
        assertNull(platform.claimable(share))
        val linkLine = platform.refusalLine(link, "Clipboard")
        val shareLine = platform.refusalLine(share, "DragAndDrop")
        assertTrue(linkLine, linkLine.contains("scheme=https"))
        assertTrue(shareLine, shareLine.contains("scheme=smb"))
        listOf("alice", "hunter2", "intranet.example", "bob:pw", "nas.home").forEach {
            assertFalse("$it in: $linkLine $shareLine", linkLine.contains(it) || shareLine.contains(it))
        }
    }

    @Test
    fun `a refused clip of 30 files asks its providers once`() {
        val clip = ClipData(
            "docs",
            arrayOf("application/pdf", ClipDescription.MIMETYPE_TEXT_URILIST),
            ClipData.Item(Uri.parse("content://$DOCS/doc0.pdf")),
        )
        (1 until 30).forEach { clip.addItem(ClipData.Item(Uri.parse("content://$DOCS/doc$it.pdf"))) }
        val platform = AndroidMediaPlatform(app)

        assertNull(platform.claimable(clip))
        platform.refusalLine(clip, "DragAndDrop")
        assertTrue("getType calls: ${CountingFiles.typeCalls}", CountingFiles.typeCalls <= 1)
    }

    private companion object {
        const val CHROME = "org.chromium.chrome.FileProvider"
        const val DOCS = "com.example.docs"
    }
}
