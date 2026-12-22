package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.INTRODUCTION_VERSION
import chat.skein.Route
import chat.skein.data.SyncKeys
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The introduction, and sign-in agreement. */
class FirstRunRoutingTest {

    private val screens = TestScreens()

    /*
     * Every container this file boots is remembered so its `appScope` can be cancelled at the
     * end. `boot()` does not merely read state: it starts the socket's reconnect loop, the
     * outbox drainer and `observeTriggers`, all on a scope with an application's lifetime and
     * none of which a returning test method stops. Left running against a `MockEngine` that
     * answers `503`, those keep retrying inside whichever test class happens to be executing
     * next — [TestScreens]' lesson, one level up: the thing that leaks is not the ViewModel
     * here, it is the container behind it.
     */
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * Every path the client asked for, in order. Concurrent for [NewChatLookupTest]'s reason:
     * `boot()` puts several coroutines through this handler at once.
     */
    private val asked = ConcurrentLinkedQueue<String>()

    /** Every body `POST /auth/verify` was sent with. */
    private val verifyBodies = ConcurrentLinkedQueue<String>()

    /**
     * A platform whose engine answers `/auth/verify` with [verify] (capturing the request body
     * on the way) and refuses everything else with `503` — every failure in this file is then
     * attributable to the one request it is actually about, not to `boot()`'s own reach for
     * `/config`, the socket or a first sync.
     */
    private fun platform(verify: String? = null) = TestPlatform().also {
        it.handler = { request ->
            val path = request.url.encodedPath
            asked += path
            when {
                path.endsWith("/auth/verify") -> {
                    (request.body as? TextContent)?.text?.let { verifyBodies += it }
                    if (verify != null) {
                        respond(verify, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    } else {
                        respondError(HttpStatusCode.ServiceUnavailable)
                    }
                }

                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
    }

    private fun container(platform: TestPlatform) = AppContainer(platform).also { booted += it }

    /** A verified session, complete profile. */
    private fun verifyResponse(consentOwed: Boolean) = """
        {"token":"tok",
         "device":{"id":"d1","name":"jvm","platform":"android","current":true},
         "user":{"id":"7","username":"asha","display_name":"Asha","avatar_url":null,"about":null}
         ${if (consentOwed) ""","consent_owed":true""" else ""}}
    """.trimIndent()

    /**
     * Poll until [predicate] holds, then return — or fail naming what was being waited for.
     *
     * `suspend` because half the things worth waiting for here are `sync_state` reads, which
     * go through the write dispatcher. On [Dispatchers.Default] for [NewChatLookupTest]'s
     * reason: the work being waited on runs on real threads, so the wait has to as well.
     */
    private suspend fun awaitThat(what: String, predicate: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate()) delay(POLL_MS) }
        } catch (timedOut: TimeoutCancellationException) {
            throw AssertionError("timed out waiting for: $what", timedOut)
        }
    }

    // --- the introduction: a fact about this installation ---------------------

    @Test
    fun `a fresh installation is introduced before it is asked for an email address`() = runTest {
        val container = container(platform())

        container.boot()

        assertEquals(
            Route.Welcome,
            container.route.value,
            "the first thing a stranger sees was an email field, which is the gap this phase exists to close",
        )
    }

    @Test
    fun `an installation that has already been introduced goes straight to the sign-in field`() = runTest {
        val container = container(platform())
        container.session.put(SyncKeys.WELCOME_SEEN_VERSION, INTRODUCTION_VERSION)

        container.boot()

        assertEquals(Route.Auth, container.route.value)
    }

    @Test
    fun `finishing the introduction records the version, so raising it is what re-introduces`() = runTest {
        val container = container(platform())

        container.introductionSeen()

        awaitThat("the introduction to have been recorded") { container.route.value == Route.Auth }
        assertEquals(
            INTRODUCTION_VERSION,
            container.session.get(SyncKeys.WELCOME_SEEN_VERSION),
            "a boolean would say only that this handset had EVER been introduced, which is the " +
                "wrong question the first time the screens are rewritten",
        )
    }

    // --- agreement at sign-in: recorded server-side, never a second screen ----

    @Test
    fun `every verify this build sends carries policy_accepted true`() = runTest {
        val container = container(platform(verify = verifyResponse(consentOwed = false)))
        val vm = screens.open(AuthViewModel(container, deviceName = "jvm"))

        vm.verify(code = "123456", pushToken = null)

        awaitThat("the verify request to have been sent") { verifyBodies.isNotEmpty() }
        assertTrue(
            verifyBodies.single().contains(""""policy_accepted":true"""),
            "EmailStep is the only road to the code step, so every verify must carry it: ${verifyBodies.single()}",
        )
    }

    @Test
    fun `a returning account's verify reaches the chat list and boots straight through, no gate`() = runTest {
        val platform = platform(verify = verifyResponse(consentOwed = false))
        val container = container(platform)
        val vm = screens.open(AuthViewModel(container, deviceName = "jvm"))

        vm.verify(code = "123456", pushToken = null)

        awaitThat("the chat list") { container.route.value == Route.ChatList }
        // `boot()`'s step (c): the outbox is empty, so it cancels the scheduler. Visible proof
        // that `boot()` actually ran on the far side of `routeTo`, not merely that the route
        // flipped — [AuthViewModel.verify]'s own docblock names the appScope/viewModelScope
        // hazard this guards against.
        awaitThat("boot to have run") { platform.outboxScheduler.cancelCalls > 0 }
    }

    @Test
    fun `a verify response that still carries consent_owed true routes to the chat list and boots`() = runTest {
        val platform = platform(verify = verifyResponse(consentOwed = true))
        val container = container(platform)
        val vm = screens.open(AuthViewModel(container, deviceName = "jvm"))

        vm.verify(code = "123456", pushToken = null)

        awaitThat("the chat list") { container.route.value == Route.ChatList }
        awaitThat("boot to have run") { platform.outboxScheduler.cancelCalls > 0 }
    }

    // --- `AuthViewModel.completeProfile()` — the brand-new-account path -------

    private fun profileResponse(userId: String, consentOwed: Boolean) = """
        {"user":{"id":"$userId","username":"$userId","display_name":"$userId","avatar_url":null,"about":null}
         ${if (consentOwed) ""","consent_owed":true""" else ""}}
    """.trimIndent()

    private fun profilePlatform(body: String) = TestPlatform().also {
        it.handler = { request ->
            if (request.url.encodedPath.endsWith("/auth/profile")) {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
    }

    @Test
    fun `completeProfile persists the new account locally and reaches the chat list`() = runTest {
        val container = container(profilePlatform(profileResponse("asha", consentOwed = false)))
        container.session.save(token = "t", userId = "", deviceId = "d1")
        val vm = screens.open(AuthViewModel(container, deviceName = "jvm"))

        vm.completeProfile("asha", "Asha")

        awaitThat("the chat list") { container.route.value == Route.ChatList }
        assertEquals(
            "asha",
            container.write.write { container.db.userQueries.byId("asha").executeAsOneOrNull() }?.username,
            "persistOwnProfile must upsert the just-completed account's own row locally",
        )
    }

    /**
     * [completeProfile persists the new account locally and reaches the chat list]'s own
     * reason applied to a response that still names the retired field: this step verifies
     * agreement server-side by way of `verify`'s own `policy_accepted`, so `completeProfile`
     * has nothing left to gate on either.
     */
    @Test
    fun `completeProfile routes to the chat list and boots even when the response still carries consent_owed true`() = runTest {
        val platform = profilePlatform(profileResponse("asha", consentOwed = true))
        val container = container(platform)
        container.session.save(token = "t", userId = "", deviceId = "d1")
        val vm = screens.open(AuthViewModel(container, deviceName = "jvm"))

        vm.completeProfile("asha", "Asha")

        awaitThat("the chat list") { container.route.value == Route.ChatList }
        awaitThat("boot to have run") { platform.outboxScheduler.cancelCalls > 0 }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
