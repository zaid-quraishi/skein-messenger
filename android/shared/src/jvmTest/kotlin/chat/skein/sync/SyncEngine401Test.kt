package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.Route
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngine401Test {

    private fun container(
        handler: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(
            io.ktor.client.request.HttpRequestData,
        ) -> io.ktor.client.request.HttpResponseData,
    ): AppContainer {
        val platform = TestPlatform()
        platform.handler = handler
        return AppContainer(platform)
    }

    @Test
    fun `a 401 from the conversation delta clears the session, routes to Auth, and keeps the outbox`() = runTest {
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/conversations")) {
                respondError(HttpStatusCode.Unauthorized)
            } else {
                respondOk("{}")
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.outbox.enqueue("message.send", "client-1", "conv1", "{}")
        assertTrue(c.outbox.hasQueued(), "the seed did not take, so the assertion after syncOnce proves nothing")

        c.syncEngine.syncOnce(SyncReason.ColdStart)

        assertNull(c.session.peek(), "a 401 must end the session, exactly as the outbox's own 401 handler does")
        assertEquals(Route.Auth, c.route.value, "AppContainer's own docblock: a 401 from anywhere lands on Route.Auth")
        assertTrue(c.outbox.hasQueued(), "an unauthenticated answer keeps the store and the outbox, unlike a revocation")
    }
}
