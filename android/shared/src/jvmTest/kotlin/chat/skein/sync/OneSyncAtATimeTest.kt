package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Two syncs over one cursor would each apply their own pages, and could commit the older last. The
 * server here does not answer until a second caller has arrived and had time to start.
 */
class OneSyncAtATimeTest {

    @Test
    fun `a second sync waits for the one that is running`() = runTest {
        val asked = AtomicInteger()
        val answer = CompletableDeferred<Unit>()
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/conversations")) asked.incrementAndGet()
            answer.await()
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        withContext(Dispatchers.Default) {
            val first = launch { c.syncEngine.syncOnce(SyncReason.ColdStart) }
            withTimeout(10.seconds) { while (asked.get() == 0) delay(5) }
            val second = launch { c.syncEngine.syncOnce(SyncReason.ColdStart) }
            delay(SETTLE_MS)

            assertEquals(1, asked.get(), "the second sync asked before the first was answered")

            answer.complete(Unit)
            first.join()
            second.join()
        }
        assertEquals(2, asked.get(), "and then took its own turn")
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}
