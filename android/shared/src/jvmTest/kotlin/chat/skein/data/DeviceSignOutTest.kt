package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sign out is revoke, then clear — and clear regardless. */
class DeviceSignOutTest {

    private class Recorder {
        val calls = mutableListOf<Pair<String, String>>()

        fun record(request: HttpRequestData) {
            calls += request.method.value to request.url.encodedPathAndQuery
        }
    }

    /** A container whose one device is `d1`, signed in, over a scriptable engine. */
    private suspend fun harness(
        handle: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(HttpRequestData) -> io.ktor.client.request.HttpResponseData,
    ): Triple<AppContainer, Recorder, TestPlatform> {
        val recorder = Recorder()
        val platform = TestPlatform()
        platform.handler = { request ->
            recorder.record(request)
            handle(request)
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return Triple(container, recorder, platform)
    }

    @Test
    fun `signOut revokes this device on the server, then clears the credential`() = runTest {
        val (c, recorder, _) = harness { respond("", HttpStatusCode.NoContent) }

        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertEquals(listOf("DELETE" to "/api/v1/devices/d1"), recorder.calls, "the revoke is a DELETE on this device's own id")
        assertNull(c.session.peek(), "the in-memory credential is gone")
        assertNull(c.session.load(), "and so is the stored one — a reboot does not sign back in")
    }

    @Test
    fun `signOut clears the credential when the revoke is refused`() = runTest {
        val (c, recorder, _) = harness { respondError(HttpStatusCode.InternalServerError) }

        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertEquals(listOf("DELETE" to "/api/v1/devices/d1"), recorder.calls, "it was attempted before it failed")
        assertNull(c.session.peek())
        assertNull(c.session.load())
    }

    /**
     * A dead network, which is the shape a real "sign me out, this thing is broken" gesture
     * usually arrives in: the engine throws rather than answering a status. `runCatching` has
     * to swallow that too, or leaving becomes impossible exactly when it is wanted most.
     */
    @Test
    fun `signOut clears the credential when the request cannot be sent at all`() = runTest {
        val (c, _, _) = harness { throw java.io.IOException("no route to host") }

        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertNull(c.session.peek())
        assertNull(c.session.load())
    }

    /**
     * The third failure and the one a status code cannot express: a server that accepts the
     * connection and then says nothing — a captive portal, a hung proxy, a phone on a train.
     *
     * Without `DeviceRepository`'s own bound the client's `HttpTimeout` would govern here and
     * the user would watch a spinner for thirty seconds to leave an app they have already
     * decided to leave. The elapsed assertion is what tells the two apart: it fails if the
     * short timeout is ever removed, which a "did it clear?" assertion alone would not.
     */
    @Test
    fun `signOut gives up on a server that never answers, and still clears`() = runTest {
        val (c, _, _) = harness { awaitCancellation() }

        val elapsed = withContext(Dispatchers.Default) {
            val started = System.nanoTime()
            c.devices.signOut()
            (System.nanoTime() - started) / 1_000_000
        }

        assertNull(c.session.peek())
        assertNull(c.session.load())
        assertTrue(elapsed < 15_000, "gave up on the repository's own bound, not on the 30s HttpTimeout (took ${elapsed}ms)")
    }

    @Test
    fun `revoking THIS device clears the credential even when the server refuses`() = runTest {
        val (c, recorder, _) = harness { respondError(HttpStatusCode.InternalServerError) }

        withContext(Dispatchers.Default) { c.devices.revoke("d1") }

        assertEquals(listOf("DELETE" to "/api/v1/devices/d1"), recorder.calls, "it went through signOut's own revoke")
        assertNull(c.session.peek(), "and cleared regardless, exactly as Sign out does")
        assertNull(c.session.load())
    }

    /** The other half of the inherited guarantee: the bound. */
    @Test
    fun `revoking THIS device gives up on the same short bound sign out uses`() = runTest {
        val (c, _, _) = harness { awaitCancellation() }

        val elapsed = withContext(Dispatchers.Default) {
            val started = System.nanoTime()
            c.devices.revoke("d1")
            (System.nanoTime() - started) / 1_000_000
        }

        assertNull(c.session.peek())
        assertTrue(elapsed < 15_000, "bounded by the repository, not by the 30s HttpTimeout (took ${elapsed}ms)")
    }

    /**
     * And the ordinary case is untouched: revoking another device is one request and leaves
     * this session exactly where it was. A delegation that swallowed every revoke into a
     * sign-out would pass the two cases above and destroy the feature.
     */
    @Test
    fun `revoking another device does not end this session`() = runTest {
        val (c, recorder, _) = harness { respond("", HttpStatusCode.NoContent) }

        withContext(Dispatchers.Default) { c.devices.revoke("d2") }

        assertEquals(listOf("DELETE" to "/api/v1/devices/d2"), recorder.calls)
        assertEquals("d1", c.session.peek()?.deviceId, "this device is still signed in")
    }

    /**
     * Signing out of a session that is already gone — a second tap, or a 401 that cleared the
     * credential first — must not throw and must not invent a device id to revoke.
     */
    @Test
    fun `signOut with no session revokes nothing and still ends clear`() = runTest {
        val platform = TestPlatform()
        val recorder = Recorder()
        platform.handler = { request ->
            recorder.record(request)
            respond("", HttpStatusCode.NoContent)
        }
        val c = AppContainer(platform)

        withContext(Dispatchers.Default) { c.devices.signOut() }

        assertTrue(recorder.calls.isEmpty(), "no id, no request")
        assertNull(c.session.peek())
    }
}
