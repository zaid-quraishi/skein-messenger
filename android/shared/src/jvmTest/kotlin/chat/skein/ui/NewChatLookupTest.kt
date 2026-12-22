package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import chat.skein.resources.Res
import chat.skein.resources.new_chat_unreachable
import chat.skein.resources.user_preview_missing
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "New chat" can reach somebody this device has never synced — and says so when it cannot.
 */
class NewChatLookupTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun awaitIdle(vm: ChatListViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.newChat.value.busy) delay(POLL_MS) }
    }

    private val stranger = """
        {"user":{"id":"77","username":"asha","display_name":"Asha","avatar_url":null,"about":null}}
    """.trimIndent()

    private val opened = """
        {"conversation":{"id":"91","type":"dm","title":null,"last_seq":0,"last_rev":0,
                         "member_count":2,"min_read_seq":0,"min_delivered_seq":0,"participants":[]},
         "users":[]}
    """.trimIndent()

    /**
     * Every path the client asked for, in order — the assertion that the SERVER was consulted.
     */
    private class Asked {
        /*
         * Concurrent, and it has to be: two coroutines append here, not one. The one the test
         * drives is `startConversation`'s `GET /users`.
         */
        val paths = ConcurrentLinkedQueue<String>()
    }

    private suspend fun harness(lookup: HttpStatusCode): Pair<AppContainer, Asked> {
        val asked = Asked()
        val platform = TestPlatform()
        platform.handler = { request ->
            asked.paths += request.url.encodedPath
            val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                request.url.encodedPath.endsWith("/users") ->
                    if (lookup.value in 200..299) respond(stranger, lookup, json) else respondError(lookup)

                else -> respond(opened, HttpStatusCode.Created, json)
            }
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return container to asked
    }

    @Test
    fun `a handle this device has never seen opens a chat, because the server is asked`() = runTest {
        val (container, asked) = harness(HttpStatusCode.OK)
        val vm = screens.open(ChatListViewModel(container))

        var openedCid: String? = null
        vm.startConversation("@asha") { openedCid = it }
        awaitIdle(vm)

        assertEquals("91", openedCid, "the sheet should have opened the DM the server answered with")
        assertTrue(
            asked.paths.any { it.endsWith("/users") },
            "the lookup must reach the server; a local-only read is what could not find a stranger",
        )
        assertNull(vm.newChat.value.error)
    }

    @Test
    fun `a handle nobody owns says so, instead of doing nothing`() = runTest {
        val (container, _) = harness(HttpStatusCode.NotFound)
        val vm = screens.open(ChatListViewModel(container))

        var openedCid: String? = null
        vm.startConversation("@nobody") { openedCid = it }
        awaitIdle(vm)

        assertNull(openedCid)
        assertEquals(Res.string.user_preview_missing, vm.newChat.value.error)
    }

    @Test
    fun `a lookup that cannot reach the server is not reported as a missing person`() = runTest {
        val (container, _) = harness(HttpStatusCode.ServiceUnavailable)
        val vm = screens.open(ChatListViewModel(container))

        vm.startConversation("@asha") {}
        awaitIdle(vm)

        assertEquals(
            Res.string.new_chat_unreachable,
            vm.newChat.value.error,
            "telling somebody whose network blinked that no such person exists sends them to " +
                "re-check a spelling that was right",
        )
    }

    @Test
    fun `the refusal clears so a corrected handle is not judged by the last one`() = runTest {
        val (container, _) = harness(HttpStatusCode.NotFound)
        val vm = screens.open(ChatListViewModel(container))

        vm.startConversation("@nobody") {}
        awaitIdle(vm)
        assertEquals(Res.string.user_preview_missing, vm.newChat.value.error)

        vm.dismissNewChatError()
        assertNull(vm.newChat.value.error)
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
