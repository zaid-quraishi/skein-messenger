package chat.skein.export

import chat.skein.AppContainer
import chat.skein.data.MediaPaths
import chat.skein.platform.TestMediaPlatform
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The export end to end, through a real [AppContainer] over in-memory SQLite and a real
 * temp-directory media platform.
 */
class ChatExporterTest {

    private class Fixture {
        val platform = TestPlatform().also { it.clock.setTo(AT) }
        val container = AppContainer(platform)
        val media: TestMediaPlatform get() = platform.media
        val exportDir: String get() = MediaPaths.exports(media)
    }

    @Test
    fun `held media is included, absent media is marked, and nothing is downloaded`() = runTest {
        val f = seeded()
        val held = f.media.stage("held-bytes", ByteArray(64) { 7 })
        f.attach("m-held", kind = "image", mime = "image/jpeg", filename = "holiday snap.JPG", localPath = held)
        f.attach("m-evicted", kind = "video", mime = "video/mp4", evicted = 1)
        f.attach("m-fetchable", kind = "document", mime = "application/pdf", filename = "terms.pdf")

        val file = assertNotNull(f.container.exporter.export(CID, "Asha Ravi", includeMedia = true, zone = TimeZone.UTC))

        assertEquals("application/zip", file.mime, "the mime is what the export WROTE, never derived from the name")
        assertEquals(
            listOf("skein-asha-ravi-120820261433.txt", "0001-holiday_snap.jpg"),
            f.media.archiveNames(file.path),
            "the transcript rides inside the archive, and exactly the one HELD attachment goes with it",
        )
        val transcript = f.transcriptIn(file.path)
        assertTrue("<media: 0001-holiday_snap.jpg>" in transcript, "an included file is named by its archive entry")
        assertTrue("<media: Video, not included>" in transcript, "a reclaimed original is named by what it was")
        assertTrue("<media: Document, not included>" in transcript, "so is one never downloaded")
        assertTrue("It is not a backup" in transcript)
    }

    @Test
    fun `an export without media carries the same markers for everything it could not include`() = runTest {
        val f = seeded()
        f.attach("m-held", kind = "image", mime = "image/jpeg", localPath = f.media.stage("held-bytes", ByteArray(64) { 7 }))
        f.attach("m-evicted", kind = "video", mime = "video/mp4", evicted = 1)

        val file = assertNotNull(f.container.exporter.export(CID, "Asha", includeMedia = false, zone = TimeZone.UTC))

        assertEquals("text/plain", file.mime)
        val text = File(file.path).readText()
        assertTrue("<media: Photo, not included>" in text, "without media, a held attachment is marked exactly as an absent one")
        assertTrue("<media: Video, not included>" in text, "and the marker for what could not be included is unchanged")
    }

    @Test
    fun `a file that vanished between being listed and being read degrades to a marker`() = runTest {
        val f = seeded()
        // The row still names a local path — the query listed it — but the bytes are gone,
        // which is `cacheDir` being reclaimable and is an ordinary state of the world.
        f.attach("m-held", kind = "image", mime = "image/jpeg", localPath = "${f.media.cacheDir()}/reclaimed")

        val file = assertNotNull(f.container.exporter.export(CID, "Asha", includeMedia = true, zone = TimeZone.UTC))

        assertEquals(listOf("skein-asha-120820261433.txt"), f.media.archiveNames(file.path))
        assertTrue("<media: Photo, not included>" in f.transcriptIn(file.path), "the entry degrades and the export completes")
    }

    @Test
    fun `exports do not accumulate`() = runTest {
        val f = seeded()
        val first = assertNotNull(f.container.exporter.export(CID, "One", includeMedia = false, zone = TimeZone.UTC))
        val second = assertNotNull(f.container.exporter.export(CID, "Two", includeMedia = false, zone = TimeZone.UTC))

        assertTrue(first.path != second.path)
        // By file name rather than by path: the exporter composes paths with '/', and a
        // Windows host hands them back with '\'. The property under test is which file
        // survives.
        assertEquals(
            listOf("skein-two-120820261433.txt"),
            f.media.list(f.exportDir).map { it.replace('\\', '/').substringAfterLast('/') },
            "the export directory is cleared at the START of each export — the previous file cannot be deleted on the way " +
                "out, because the grant is read at the receiving application's leisure",
        )
    }

    @Test
    fun `a refused archive leaves nothing behind and reports failure`() = runTest {
        val f = seeded()
        f.media.onArchive = { _, _ -> false }

        assertNull(f.container.exporter.export(CID, "Asha", includeMedia = true, zone = TimeZone.UTC))
        assertEquals(emptyList(), f.media.list(f.exportDir), "no partial file may be left where a completed export would be")
    }

    @Test
    fun `a cancelled export deletes its partial file and rethrows`() = runTest {
        val f = seeded()
        f.media.onArchive = { _, _ -> throw CancellationException("the user stopped it") }

        var cancelled = false
        try {
            f.container.exporter.export(CID, "Asha", includeMedia = true, zone = TimeZone.UTC)
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled, "cancellation must propagate rather than being swallowed into a null")
        assertEquals(
            emptyList(),
            f.media.list(f.exportDir),
            "the cleanup runs under NonCancellable precisely so a cancelled job still tidies up",
        )
    }

    // --- fixture ------------------------------------------------------------

    private suspend fun seeded(): Fixture {
        val f = Fixture()
        f.container.write.write {
            f.container.db.userQueries.upsertUser("u-asha", "asha", "Asha", null, null, 0L)
            f.container.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            listOf("m-held", "m-evicted", "m-fetchable").forEachIndexed { i, id ->
                f.container.db.messageQueries.upsertFromServer(
                    localId = id, serverId = "srv-$id", cid = CID, senderId = "u-asha", parentId = null,
                    seq = i + 1L, rev = i + 1L, type = "media", body = null,
                    createdAt = AT + i, localCreatedAt = AT + i, editedAt = null, deletedAt = null,
                )
            }
        }
        return f
    }

    private suspend fun Fixture.attach(
        localId: String,
        kind: String,
        mime: String,
        filename: String? = null,
        localPath: String? = null,
        evicted: Long = 0,
    ) = container.write.write {
        container.db.attachmentQueries.upsertFromServer(
            localId = localId, serverId = "att-$localId", kind = kind, mime = mime, size = 64,
            width = null, height = null, durationMs = null, blurhash = null, filename = filename, evicted = evicted,
            animated = 0, borderless = 0,
        )
        if (localPath != null) container.db.attachmentQueries.setLocalPath(localPath, localId)
    }

    private fun Fixture.transcriptIn(archivePath: String): String {
        val name = media.archiveNames(archivePath).first { it.endsWith(".txt") }
        return ZipFile(File(archivePath)).use { zip -> zip.getInputStream(zip.getEntry(name)).readBytes().decodeToString() }
    }

    private companion object {
        const val CID = "conv1"

        /**
         * 2026-08-12T14:33:00Z, set on the virtual clock so the stamped file names are
         * deterministic on every machine.
         */
        const val AT = 1_786_545_180_000L
    }
}
