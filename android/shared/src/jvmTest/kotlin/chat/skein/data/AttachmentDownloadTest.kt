package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentDownloadTest {

    private val original = ByteArray(512) { (it % 251).toByte() }
    private val thumbnail = ByteArray(48) { (it % 97).toByte() }

    private class Calls {
        val paths = mutableListOf<String>()
    }

    private suspend fun arrange(
        evictedOriginal: Boolean = false,
        original: ByteArray,
        thumbnail: ByteArray,
    ): Triple<TestPlatform, AppContainer, Calls> {
        val calls = Calls()
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            calls.paths += path
            when {
                path.endsWith("/thumb") -> respond(thumbnail, HttpStatusCode.OK)

                path.contains("/attachments/") && evictedOriginal -> respond(
                    """{"error":{"code":"attachment_evicted","message":"gone"}}""",
                    HttpStatusCode.Gone,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                path.contains("/attachments/") -> respond(original, HttpStatusCode.OK)

                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
        val container = AppContainer(platform)
        container.session.save("t", "me", "d1")
        container.messages.applyServerMessages(
            "conv1",
            listOf(
                WireMessage(
                    id = "srv-1",
                    senderId = "peer",
                    seq = 1,
                    rev = 1,
                    type = MessageType.MEDIA,
                    createdAt = "2026-08-09T10:00:00.000Z",
                    attachment = WireAttachment("att-1", AttachmentKind.IMAGE, "image/webp", 512, 800, 600, null, "LKO2?U%2Tw=w"),
                ),
            ),
        )
        return Triple(platform, container, calls)
    }

    @Test
    fun `a download writes the original into the cache directory and records the path`() = runTest {
        val (platform, c, calls) = arrange(original = original, thumbnail = thumbnail)

        val state = c.attachments.download("srv-1")

        assertEquals(AttachmentState.HELD, state)
        assertEquals(listOf("/api/v1/attachments/att-1"), calls.paths)
        val row = assertNotNull(c.db.attachmentQueries.byLocalId("srv-1").executeAsOneOrNull())
        val path = assertNotNull(row.local_path)
        assertTrue(path.startsWith(platform.media.cacheDir()), "incoming bytes belong in the reclaimable directory, not the outbox")
        assertContentEquals(original, platform.media.bytesAt(path))
        assertEquals(AttachmentState.HELD, row.state())
    }

    /** Idempotent, and cheap: a row already held short-circuits before any request. */
    @Test
    fun `a second download of a held attachment makes no request`() = runTest {
        val (_, c, calls) = arrange(original = original, thumbnail = thumbnail)
        c.attachments.download("srv-1")

        assertEquals(AttachmentState.HELD, c.attachments.download("srv-1"))
        assertEquals(1, calls.paths.size)
    }

    /**
     * The 410. Recorded locally through the monotonic `setEvicted`, so the next render shows
     * the evicted label and no further request is made — a client that kept retrying would
     * meet `ThrottleClientErrors`, which is why the server excludes 410 from it in the first
     * place, and would still never get the bytes.
     */
    @Test
    fun `a 410 marks the attachment evicted locally and stops asking`() = runTest {
        val (platform, c, calls) = arrange(evictedOriginal = true, original = original, thumbnail = thumbnail)

        val state = c.attachments.download("srv-1")

        assertEquals(AttachmentState.EVICTED, state)
        val row = assertNotNull(c.db.attachmentQueries.byLocalId("srv-1").executeAsOneOrNull())
        assertEquals(1L, row.evicted)
        assertNull(row.local_path, "no bytes, and nothing that could be mistaken for bytes")
        assertEquals(AttachmentState.EVICTED, row.state())
        assertTrue(platform.media.list(platform.media.cacheDir()).isEmpty(), "no truncated file left behind")

        assertEquals(AttachmentState.EVICTED, c.attachments.download("srv-1"))
        assertEquals(1, calls.paths.size, "an evicted row never asks again")
    }

    /**
     * The thumbnail outlives the original. Its route is structurally incapable of `410`, so an
     * evicted attachment still renders as a blurred picture with an honest label rather than
     * as a hole in the conversation.
     */
    @Test
    fun `the thumbnail is still fetchable after the original was evicted`() = runTest {
        val (platform, c, _) = arrange(evictedOriginal = true, original = original, thumbnail = thumbnail)
        c.attachments.download("srv-1")

        assertTrue(c.attachments.downloadThumb("srv-1"))

        val row = assertNotNull(c.db.attachmentQueries.byLocalId("srv-1").executeAsOneOrNull())
        assertEquals(1L, row.evicted, "still evicted")
        val thumbPath = assertNotNull(row.thumb_path)
        assertContentEquals(thumbnail, platform.media.bytesAt(thumbPath))
    }

    /**
     * The boot sweep — the client mirror of the server's orphan sweep, and the only thing
     * standing between a kill-mid-compose and a permanently orphaned 25 MB video.
     * `filesDir/outbox` is deliberately not OS-reclaimable, so nothing else will ever clean it.
     */
    @Test
    fun `the boot sweep deletes staged files no outbox row still claims`() = runTest {
        val (platform, c, _) = arrange(original = original, thumbnail = thumbnail)
        val live = c.messages.sendMedia("conv1", staged(platform, "live"))
        val orphan = platform.media.stage("dead-client-id", ByteArray(8))
        val orphanThumb = platform.media.stage("dead-client-id.t", ByteArray(4))

        val deleted = c.attachments.sweepStagedFiles()

        assertEquals(2, deleted, "the orphan and its thumbnail")
        assertTrue(!platform.media.exists(orphan))
        assertTrue(!platform.media.exists(orphanThumb))
        val stillQueued = assertNotNull(c.db.attachmentQueries.byLocalId(live).executeAsOneOrNull())
        assertTrue(platform.media.exists(assertNotNull(stillQueued.local_path)), "a queued upload's bytes must survive the sweep")
    }

    private fun staged(platform: TestPlatform, name: String): StagedMedia {
        val path = platform.media.stage(name, ByteArray(32))
        return StagedMedia(
            kind = AttachmentKind.IMAGE,
            mime = "image/jpeg",
            size = 32,
            path = path,
            thumbPath = platform.media.stage("$name.t", ByteArray(8)),
            width = 10,
            height = 10,
            blurhash = "LKO2?U%2Tw=w",
        )
    }
}
