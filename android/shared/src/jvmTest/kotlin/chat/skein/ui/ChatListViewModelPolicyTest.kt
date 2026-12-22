package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import chat.skein.sync.SyncReason
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.content.TextContent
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ChatListViewModel.policyUsed] / [ChatListViewModel.policyDismissed]: agreement to a changed
 * policy is recorded on the first use of the chat list while the notice is on it, once per
 * version, and never from a sync.
 */
class ChatListViewModelPolicyTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
    private val recorded = """{"consent_version":2,"consented_at":"2026-09-22T12:00:00.000Z"}"""
    private val owing = """{"conversations":[],"users":[],"removed":[],"badge":0,"policy_version":2}"""

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun container(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): AppContainer {
        val platform = TestPlatform()
        platform.handler = handler
        return AppContainer(platform).also { booted += it }
    }

    private suspend fun awaitThat(what: String, predicate: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(5_000) { while (!predicate()) delay(10) }
        } catch (timedOut: TimeoutCancellationException) {
            throw AssertionError("timed out waiting for: $what", timedOut)
        }
    }

    /** A settle long enough for a stray second post to have gone out if one were coming. */
    private suspend fun settle() = withContext(Dispatchers.Default) { delay(200) }

    @Test
    fun `the first use posts POST me consent naming the shown version, and every later use posts nothing`() = runTest {
        val bodies = ConcurrentLinkedQueue<String>()
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/me/consent")) {
                (request.body as? TextContent)?.text?.let { bodies += it }
                respond(recorded, HttpStatusCode.OK, json)
            } else {
                respond(owing, HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()
        val vm = screens.open(ChatListViewModel(c))

        vm.policyUsed()
        vm.policyUsed()
        awaitThat("the post to have gone out") { bodies.isNotEmpty() }
        vm.policyUsed()
        settle()

        assertEquals(listOf("""{"version":2}"""), bodies.toList(), "one record per version, however many touches follow")
    }

    @Test
    fun `use with no notice on screen posts nothing`() = runTest {
        val posted = AtomicInteger(0)
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/me/consent")) posted.incrementAndGet()
            respond("""{"conversations":[],"users":[],"removed":[],"badge":0}""", HttpStatusCode.OK, json)
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()
        val vm = screens.open(ChatListViewModel(c))

        vm.policyUsed()
        settle()

        assertEquals(0, posted.get(), "nothing is owed, so nothing is recorded")
    }

    @Test
    fun `a failed post hides the notice, and the next delta naming the version brings it back for one more post`() = runTest {
        val attempts = AtomicInteger(0)
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/me/consent")) {
                if (attempts.incrementAndGet() ==
                    1
                ) {
                    respondError(HttpStatusCode.InternalServerError)
                } else {
                    respond(recorded, HttpStatusCode.OK, json)
                }
            } else {
                respond(owing, HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()
        val vm = screens.open(ChatListViewModel(c))

        vm.policyUsed()
        awaitThat("the 500 to land and hide the notice") { attempts.get() == 1 && c.syncEngine.policyNotice.value == null }

        vm.policyUsed()
        settle()
        assertEquals(1, attempts.get(), "a hidden notice is not in use; a failing server is not asked on every touch")

        c.syncEngine.refreshConversations()
        assertEquals(2, c.syncEngine.policyNotice.value, "the account still owes, so the next delta shows it again")

        vm.policyUsed()
        awaitThat("the retry") { attempts.get() == 2 }
    }

    @Test
    fun `closing the notice is use, so it records once and then hides it`() = runTest {
        val posted = ConcurrentLinkedQueue<String>()
        val c = container { request ->
            if (request.url.encodedPath.endsWith("/me/consent")) {
                (request.body as? TextContent)?.text?.let { posted += it }
                respond(recorded, HttpStatusCode.OK, json)
            } else {
                respond(owing, HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.syncEngine.refreshConversations()
        val vm = screens.open(ChatListViewModel(c))

        vm.policyDismissed()

        assertNull(c.syncEngine.policyNotice.value)
        awaitThat("the close to have recorded") { posted.isNotEmpty() }
        vm.policyDismissed()
        settle()
        assertEquals(listOf("""{"version":2}"""), posted.toList(), "dismissing records nothing FURTHER")
    }

    @Test
    fun `a sync with no chat list ever composed never posts to me consent`() = runTest {
        val hitConsent = AtomicBoolean(false)
        val c = container { request ->
            when {
                request.url.encodedPath.endsWith("/me/consent") -> {
                    hitConsent.set(true)
                    respondError(HttpStatusCode.InternalServerError)
                }

                request.url.encodedPath.endsWith("/conversations") -> respond(owing, HttpStatusCode.OK, json)

                else -> respond("{}", HttpStatusCode.OK, json)
            }
        }
        c.session.save(token = "t", userId = "me", deviceId = "d1")

        c.syncEngine.syncOnce(SyncReason.Push)
        settle()

        assertEquals(2, c.syncEngine.policyNotice.value, "the delta still ran and still learnt the version")
        assertTrue(!hitConsent.get(), "recording lives only on a use of the chat list, never in a sync path")
    }
}
