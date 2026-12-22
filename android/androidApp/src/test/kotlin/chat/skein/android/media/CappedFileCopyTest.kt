package chat.skein.android.media

import chat.skein.media.CappedCopy
import chat.skein.media.MediaCaps
import chat.skein.media.bytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/**
 * [MediaEncoder.copyCappedToFile] on its own: a plain JVM test, like
 * [chat.skein.android.DeepLinksTest] — no Android framework class is involved, only
 * `java.io.File`/`InputStream` and `MediaEncoder`'s own `internal` visibility (same module,
 * same reason `DeepLinksTest` needs no Robolectric).
 */
class CappedFileCopyTest {

    /**
     * Throws once [failAfter] bytes have been read from it — a truncated read or a dying
     * content provider, the case [copy]'s old `try`-less body had no `finally` for.
     */
    private class ThrowingInputStream(private val total: Int, private val failAfter: Int) : InputStream() {
        private var read = 0

        override fun read(): Int = throw UnsupportedOperationException("not used by copyCapped's buffered read")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (read >= failAfter) throw IOException("source died after $failAfter bytes")
            val n = minOf(len, total - read, failAfter - read)
            if (n <= 0) return -1
            read += n
            return n
        }
    }

    @Test
    fun `a source that throws mid-copy leaves no partial file`(): Unit = runBlocking {
        val file = Files.createTempFile("capped-copy-throw", ".bin").toFile()
        assertTrue(file.delete()) // the helper must create it itself, not merely reuse an existing empty one

        val source = ThrowingInputStream(total = 4_096, failAfter = 1_024)
        var threw = false
        try {
            MediaEncoder.copyCappedToFile(source, file, cap = MediaCaps.IMAGE_BYTES)
        } catch (e: IOException) {
            threw = true
        }

        assertTrue("copyCappedToFile must propagate the source's failure, not swallow it", threw)
        assertFalse(
            "a copy that threw mid-write must leave no partial file on disk — " +
                "today's uncapped `copy()` via `file.writeChannel()` has no `finally` at all and the " +
                "async writer coroutine may not even have failed yet when this assertion runs",
            file.exists(),
        )
    }

    /**
     * The Windows-specific half of the leak: `File.writeChannel()`'s `GlobalScope.reader`
     * keeps a `RandomAccessFile` open until ITS OWN coroutine notices the channel closed,
     * which is not synchronised with `copyCapped` returning. `file.length()` matching the
     * reported byte count, and `file.delete()` succeeding, both require the sink to already be
     * closed by the time this function returns — which only a caller-owned
     * `FileOutputStream(...).use { }` guarantees.
     */
    @Test
    fun `the file is fully written and closed the instant the call returns`(): Unit = runBlocking {
        val file = Files.createTempFile("capped-copy-complete", ".bin").toFile()
        val bytes = ByteArray(50_000) { it.toByte() }

        val result = MediaEncoder.copyCappedToFile(bytes.inputStream(), file, cap = MediaCaps.IMAGE_BYTES)

        assertEquals(CappedCopy.Complete(50_000L), result)
        assertEquals(
            "the file on disk must already hold every byte — a leaked async writer would still be " +
                "flushing, and a reader racing this call (scanAndThumbnailFromFile) could see a short file",
            50_000L,
            file.length(),
        )
        assertTrue(
            "delete() failing means something still holds the file open — the leaked " +
                "`GlobalScope.reader` coroutine behind `File.writeChannel()`, on a platform (Windows) " +
                "that refuses to unlink an open handle",
            file.delete(),
        )
    }

    @Test
    fun `a source past the cap stops at cap plus one and leaves no file`(): Unit = runBlocking {
        val file = Files.createTempFile("capped-copy-video", ".bin").toFile()
        assertTrue(file.delete())
        val oversized = ByteArray((MediaCaps.VIDEO_BYTES + 1).toInt())

        val result = MediaEncoder.copyCappedToFile(oversized.inputStream(), file, cap = MediaCaps.VIDEO_BYTES)

        val overCap = result as? CappedCopy.OverCap
            ?: error("expected OverCap for a ${oversized.size}-byte source against a ${MediaCaps.VIDEO_BYTES}-byte cap, got $result")
        assertEquals(MediaCaps.VIDEO_BYTES + 1, overCap.bytes())
        assertFalse(
            "an over-cap copy must not leave a multi-hundred-megabyte partial file behind — " +
                "today's uncapped MediaEncoder.copy() would have written every byte of an attacker's " +
                "unbounded stream before anything noticed",
            file.exists(),
        )
    }
}
