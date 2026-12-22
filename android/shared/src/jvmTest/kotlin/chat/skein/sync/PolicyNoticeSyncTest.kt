package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * [SyncEngine.policyNotice]: what the chat list's notice shows, owned by the conversation
 * delta.
 *
 * The server names `policy_version` on every page while the account owes it, so a page without
 * the key is the server saying nothing is owed — another device recorded, or nothing ever was —
 * and it clears the notice. The one exception is a page naming the version this session has
 * already posted, which must not bring back a notice the reader closed. And the notice belongs
 * to the session: when it ends, the next account in the process starts with none.
 */
class PolicyNoticeSyncTest {

    private val booted = mutableListOf<AppContainer>()
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun container(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): AppContainer {
        val platform = TestPlatform()
        platform.handler = handler
        return AppContainer(platform).also { booted += it }
    }

    private fun page(policyVersion: Int?) = if (policyVersion == null) {
        """{"conversations":[],"users":[],"removed":[],"badge":0}"""
    } else {
        """{"conversations":[],"users":[],"removed":[],"badge":0,"policy_version":$policyVersion}"""
    }

    private suspend fun awaitThat(what: String, predicate: () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(5_000) { while (!predicate()) delay(10) }
        } catch (timedOut: TimeoutCancellationException) {
            throw AssertionError("timed out waiting for: $what", timedOut)
        }
    }

    @Test
    fun `a delta naming policy_version sets the notice, and a later page without it clears it`() = runTest {
        var owed: Int? = 2
        val c = container { request ->
            if (request.url.encodedPath.endsWith(
                    "/conversations",
                )
            ) {
                respond(page(owed), HttpStatusCode.OK, json)
            } else {
                respond("{}", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.syncEngine.refreshConversations()
        assertEquals(2, c.syncEngine.policyNotice.value, "the delta named version 2, so the notice must show it")

        // Another device recorded: the server stops naming it, on every page.
        owed = null
        c.syncEngine.refreshConversations()
        assertNull(
            c.syncEngine.policyNotice.value,
            "the server names the version on every page while it is owed, so a page without it means nothing is owed",
        )
    }

    @Test
    fun `a delta that raced the post does not bring back a notice the reader closed`() = runTest {
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/conversations")) {
                respond(page(2), HttpStatusCode.OK, json)
            } else {
                respond("""{"consent_version":2,"consented_at":"2026-09-22T12:00:00.000Z"}""", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()

        c.syncEngine.policyUsed(c.appScope)
        c.syncEngine.dismissPolicyNotice()
        // A delta computed before the write landed still names 2.
        c.syncEngine.refreshConversations()

        assertNull(c.syncEngine.policyNotice.value, "version 2 is already posted by this session; the closed notice stays closed")
    }

    @Test
    fun `dismissPolicyNotice hides it`() = runTest {
        val c = container { request ->
            if (request.url.encodedPath.endsWith(
                    "/conversations",
                )
            ) {
                respond(page(2), HttpStatusCode.OK, json)
            } else {
                respond("{}", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()
        assertEquals(2, c.syncEngine.policyNotice.value, "the seed did not take, so the assertion below proves nothing")

        c.syncEngine.dismissPolicyNotice()

        assertNull(c.syncEngine.policyNotice.value)
    }

    @Test
    fun `a delta naming nothing leaves an unowed account with no notice`() = runTest {
        val c = container { request ->
            if (request.url.encodedPath.endsWith(
                    "/conversations",
                )
            ) {
                respond(page(null), HttpStatusCode.OK, json)
            } else {
                respond("{}", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.syncEngine.refreshConversations()

        assertNull(c.syncEngine.policyNotice.value, "nothing was ever owed, so nothing should be shown")
    }

    @Test
    fun `the session ending forgets the notice`() = runTest {
        val c = container { request ->
            if (request.url.encodedPath.endsWith(
                    "/conversations",
                )
            ) {
                respond(page(2), HttpStatusCode.OK, json)
            } else {
                respond("{}", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        // `boot()` arms the session collector that every session end converges on.
        c.boot()
        awaitThat("the boot sync to learn version 2") { c.syncEngine.policyNotice.value == 2 }

        c.session.clear()

        awaitThat("the notice to be forgotten when the session ended") { c.syncEngine.policyNotice.value == null }
    }
}
