package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.AttachmentState
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AnimatedFetchTest {

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() = Dispatchers.resetMain()

    @Test
    fun `download called twice at once for one id makes one request`() = runTest {
        val f = fixture("m1")
        var requestCount = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.platform.handler = {
            requestCount++
            started.complete(Unit)
            release.await()
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif"))
        }

        val job1 = async(Dispatchers.Unconfined) { f.container.attachments.download("m1") }
        started.await()
        val job2 = async(Dispatchers.Unconfined) { f.container.attachments.download("m1") }
        release.complete(Unit)

        assertEquals(AttachmentState.HELD, job1.await())
        assertEquals(AttachmentState.HELD, job2.await())
        assertEquals(1, requestCount, "the second caller joined the first's in-flight fetch rather than starting its own")
    }

    @Test
    fun `cancelling one caller does not cancel a fetch another caller is still awaiting`() = runTest {
        val f = fixture("m1")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.platform.handler = {
            started.complete(Unit)
            release.await()
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif"))
        }

        // The bubble's own automatic fetch...
        val bubbleJob = async(Dispatchers.Unconfined) { f.container.attachments.download("m1") }
        started.await()
        // ...and the viewer's tap, joining the SAME in-flight download.
        val viewerJob = async(Dispatchers.Unconfined) { f.container.attachments.download("m1") }

        // The bubble scrolls away and cancels its own coroutine — must NOT take the viewer's
        // fetch down with it (`AttachmentRepository.fetch`'s own reference count is the
        // fence).
        bubbleJob.cancel()
        release.complete(Unit)

        assertEquals(AttachmentState.HELD, viewerJob.await(), "the viewer's own await must not throw")
        assertNotNull(f.container.attachments.byLocalId("m1")?.local_path)
    }

    @Test
    fun `the last caller cancelling DOES abort the underlying request`() = runTest {
        val f = fixture("m1")
        var requestCount = 0
        val started = CompletableDeferred<Unit>()
        val stuck = CompletableDeferred<Unit>() // never completed — the request hangs until cancelled
        f.platform.handler = {
            requestCount++
            started.complete(Unit)
            stuck.await()
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif"))
        }

        val onlyCaller = async(Dispatchers.Unconfined) { f.container.attachments.download("m1") }
        started.await()
        onlyCaller.cancel()
        onlyCaller.join()

        // A moment for the (deliberately independent) underlying coroutine to actually unwind
        // — real time, since it dispatches off the test scheduler entirely (AuthResendTest's
        // rule).
        withContext(Dispatchers.Default) { delay(50) }

        assertNull(f.container.attachments.byLocalId("m1")?.local_path, "a cancelled fetch writes nothing")
        assertEquals(1, requestCount, "the request WAS issued — this proves it was aborted, not merely never started")

        // The single flight forgot this id once its last caller left, so a fresh request tries
        // again.
        f.platform.handler = { respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif")) }
        assertEquals(AttachmentState.HELD, f.container.attachments.download("m1"))
    }

    @Test
    fun `a cancelled ensureAnimated job aborts its request and leaves local_path NULL`() = runTest {
        val f = fixture("m1")
        val screens = TestScreens()
        val vm = screens.open(ConversationViewModel(f.container, CID))
        val started = CompletableDeferred<Unit>()
        val stuck = CompletableDeferred<Unit>()
        f.platform.handler = {
            started.complete(Unit)
            stuck.await()
            respond(BYTES, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/gif"))
        }

        val job = vm.ensureAnimated("m1")
        started.await()
        job.cancel()
        job.join()
        withContext(Dispatchers.Default) { delay(50) }

        assertNull(f.container.attachments.byLocalId("m1")?.local_path)
        screens.closeAll()
    }

    // --- fixture -------------------------------------------------------------------------

    private class Fixture(val platform: TestPlatform, val container: AppContainer)

    private suspend fun fixture(localId: String): Fixture {
        val platform = TestPlatform()
        val container = AppContainer(platform)
        container.write.write {
            container.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            container.db.messageQueries.upsertFromServer(
                localId = localId, serverId = "srv-$localId", cid = CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "media", body = null,
                createdAt = 1, localCreatedAt = 1, editedAt = null, deletedAt = null,
            )
            container.db.attachmentQueries.upsertFromServer(
                localId = localId, serverId = "att-$localId", kind = "image", mime = "image/gif", size = BYTES.size.toLong(),
                width = 4, height = 4, durationMs = null, blurhash = null, filename = null, evicted = 0,
                animated = 1, borderless = 0,
            )
        }
        return Fixture(platform, container)
    }

    private companion object {
        const val CID = "conv1"
        val BYTES = ByteArray(64) { it.toByte() }
    }
}
