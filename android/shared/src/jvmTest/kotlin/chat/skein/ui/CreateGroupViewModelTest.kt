package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.content.TextContent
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CreateGroupViewModelTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * Waits for the attempt to finish. Safe against a race by construction: `create` sets
     * `busy` synchronously, before it launches anything, so this can never observe the idle
     * state that preceded the call it is waiting on.
     */
    private suspend fun awaitIdle(vm: CreateGroupViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.ui.value.busy) delay(POLL_MS) }
    }

    private val created = """
        {"conversation":{"id":"91","type":"group","title":"Sunday football","last_seq":1,"last_rev":1,
                         "member_count":1,"min_read_seq":0,"min_delivered_seq":0,"participants":[]},
         "users":[]}
    """.trimIndent()

    /** Every `creation_key` the client put on the wire, in order. */
    private class Keys {
        val sent = mutableListOf<String>()

        fun record(body: Any?) {
            val text = (body as? TextContent)?.text ?: return
            Regex(""""creation_key":"([^"]+)"""").find(text)?.let { sent += it.groupValues[1] }
        }
    }

    private suspend fun harness(vararg responses: HttpStatusCode): Pair<AppContainer, Keys> {
        val keys = Keys()
        val platform = TestPlatform()
        var call = 0
        platform.handler = { request ->
            keys.record(request.body)
            val status = responses.getOrElse(call++) { HttpStatusCode.Created }
            if (status.value in 200..299) {
                respond(created, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(status)
            }
        }
        val container = AppContainer(platform)
        container.session.save(token = "t", userId = "me", deviceId = "d1")
        return container to keys
    }

    private fun CreateGroupViewModel.titled(title: String = "Sunday football") = also { it.setTitle(title) }

    /**
     * A timeout is not "did it fail?" — it is "did it commit?", and the answer is unknowable
     * from this side. Retrying with a fresh key would mint a second group full of the same
     * people; retrying with the same one lands on the `(created_by, creation_key)` index and
     * returns the first group's identical response.
     */
    @Test
    fun `a transient failure is retried with the same creation key`() = runTest {
        val (container, keys) = harness(HttpStatusCode.ServiceUnavailable, HttpStatusCode.Created)
        var openedId: String? = null

        val vm = screens.open(CreateGroupViewModel(container)).titled()
        vm.create { openedId = it }
        awaitIdle(vm)

        assertEquals(2, keys.sent.size, "one retry")
        assertEquals(keys.sent[0], keys.sent[1], "the SAME key — a fresh one would mint a second group")
        assertEquals("91", openedId)
    }

    /**
     * The user's own retry after the automatic one gave up must also carry the key: the server
     * may already hold a group under it, and only that key can find it again.
     */
    @Test
    fun `the key survives an exhausted attempt so a manual retry still finds the first group`() = runTest {
        val (container, keys) = harness(
            HttpStatusCode.ServiceUnavailable,
            HttpStatusCode.ServiceUnavailable,
            HttpStatusCode.Created,
        )
        val vm = screens.open(CreateGroupViewModel(container)).titled()

        vm.create { }
        awaitIdle(vm)
        assertNotNull(vm.ui.value.error, "the attempt surfaced its failure rather than retrying forever")
        assertTrue(!vm.ui.value.busy)

        vm.create { }
        awaitIdle(vm)

        assertEquals(3, keys.sent.size)
        assertEquals(1, keys.sent.toSet().size, "all three attempts are one attempt, so all three carry one key")
    }

    /**
     * A `4xx` is terminal — the request was refused on its merits and no key makes it succeed
     * — so the attempt ends and its key with it. Reusing a key across two genuinely different
     * attempts would make the second silently return the first's group.
     */
    @Test
    fun `a terminal failure ends the attempt and its key`() = runTest {
        val (container, keys) = harness(HttpStatusCode.UnprocessableEntity, HttpStatusCode.Created)
        val vm = screens.open(CreateGroupViewModel(container)).titled()

        vm.create { }
        awaitIdle(vm)
        assertEquals(1, keys.sent.size, "a 422 is not retried")
        assertNotNull(vm.ui.value.error)

        vm.create { }
        awaitIdle(vm)

        assertEquals(2, keys.sent.size)
        assertTrue(keys.sent[0] != keys.sent[1], "a new attempt mints a new key")
    }

    /** One key per attempt, and success ends the attempt: the next create is a new group. */
    @Test
    fun `a second group after a successful one uses a new key`() = runTest {
        val (container, keys) = harness()
        val vm = screens.open(CreateGroupViewModel(container))

        vm.titled("First").create { }
        awaitIdle(vm)
        vm.titled("Second").create { }
        awaitIdle(vm)

        assertEquals(2, keys.sent.size)
        assertTrue(keys.sent[0] != keys.sent[1])
    }

    @Test
    fun `an invalid title is refused without a request`() = runTest {
        val (container, keys) = harness()
        val vm = screens.open(CreateGroupViewModel(container))

        vm.setTitle("   ")
        vm.create { }
        awaitIdle(vm)

        assertEquals(0, keys.sent.size)
        assertTrue(!vm.ui.value.canCreate)
        assertNotNull(vm.ui.value.titleError)
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 15_000L
        const val POLL_MS = 5L
    }
}
