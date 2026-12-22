package chat.skein.net

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.data.AppLockSlot
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DecoyNoNetworkTest {

    private val sent = mutableListOf<String>()

    private fun decoyContainer(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            when {
                request.url.encodedPath.endsWith("/config") ->
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

                request.method == io.ktor.http.HttpMethod.Delete && request.url.encodedPath.contains("/devices/") ->
                    respond("", HttpStatusCode.NoContent)

                else -> respondError(HttpStatusCode.InternalServerError)
            }
        }
        return AppContainer(platform)
    }

    /**
     * Arms a real + decoy PIN and drives the container into `LockState.Decoy`, waiting for the
     * `appScope`-dispatched transition `unlock()` starts.
     */
    private suspend fun enterDecoy(c: AppContainer) {
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        // `enterUnlocked` acts only from `LockState.Locked` — `chatListOrGate()` is the one
        // function that puts it there, exactly as a cold `boot()` would.
        assertEquals(Route.Locked, c.chatListOrGate())
        val result = c.unlock("222222")
        assertIs<chat.skein.data.AppLockVerifyResult.Matched>(result)
        assertEquals(AppLockSlot.Decoy, result.slot)
        // Real dispatcher, not `runTest`'s virtual one (`AppContainerTriggersTest`'s own
        // reason): `enterUnlocked` is dispatched onto `appScope`, which runs on
        // `Dispatchers.Default`, and `runTest`'s scheduler auto-advances a virtual
        // `withTimeout` the instant the test coroutine looks idle — firing before that real
        // background transition ever lands.
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { c.lockState.first { it == LockState.Decoy } }
        }
    }

    @Test
    fun `an account-scoped call under decoy throws UnreachableHostException and never reaches the engine`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        var threw: Throwable? = null
        try {
            c.api.devices()
        } catch (e: Throwable) {
            threw = e
        }

        assertIs<UnreachableHostException>(threw, "the refusal must not be a status classify() could read")
        assertEquals(emptyList(), sent, "the request must never reach the mock engine at all")
    }

    @Test
    fun `a refusal reads like an ordinary connection failure and never names what refused it`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        val threw = runCatching { c.api.devices() }.exceptionOrNull()

        assertIs<java.io.IOException>(threw, "a refusal is an I/O failure, the class every caller already treats as offline")
        listOf(threw.message.orEmpty(), threw.toString()).forEach { text ->
            listOf("decoy", "hidden", "duress", "refused").forEach { word ->
                assertFalse(text.contains(word, ignoreCase = true), "'$word' must never reach a screen: $text")
            }
        }
    }

    @Test
    fun `stories refresh is silently refused and the snapshot stays null`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        c.stories.refresh()

        assertEquals(null, c.stories.snapshot.value, "no story request may succeed under decoy")
        assertEquals(emptyList(), sent.filter { it.contains("/stories") }, "GET /stories must never be issued")
    }

    @Test
    fun `config is admitted under decoy`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        c.api.runtimeConfig()

        assertTrue(sent.any { it == "GET /api/v1/config" }, "the update check must keep answering while decoy: $sent")
    }

    @Test
    fun `this device's own revoke is admitted on the sign-out path, another device's is not`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        // This device's own id: the decoy sign-out path.
        c.api.revokeDevice("d1")
        assertTrue(sent.any { it == "DELETE /api/v1/devices/d1" }, "this device's own revoke must reach the engine: $sent")

        sent.clear()
        var threw: Throwable? = null
        try {
            c.api.revokeDevice("some-other-device")
        } catch (e: Throwable) {
            threw = e
        }
        assertIs<UnreachableHostException>(threw, "another device's revoke is not one of the two admitted exceptions")
        assertEquals(emptyList(), sent, "and must never reach the engine")
    }

    @Test
    fun `lookup, create-DM, profile update, device-link confirm, account deletion and another user's avatar are all refused`() = runTest {
        val c = decoyContainer()
        enterDecoy(c)

        val calls: List<Pair<String, suspend () -> Unit>> = listOf(
            "users.lookup" to { c.api.userByUsername("alice") },
            "createDirectConversation" to { c.api.createDirectConversation("u9") },
            "updateProfile" to { c.api.updateProfile("New Name", null) },
            "confirmDeviceLink" to { c.api.confirmDeviceLink("ABCDEF") },
            "deleteAccount" to { c.api.deleteAccount("DELETE") },
            "another user's avatar" to {
                c.http.get("https://example.invalid/avatars/someone-else.jpg") {}
                Unit
            },
        )

        calls.forEach { (name, call) ->
            var threw: Throwable? = null
            try {
                call()
            } catch (e: Throwable) {
                threw = e
            }
            assertIs<UnreachableHostException>(threw, "$name must be refused under decoy, not merely fail")
        }
        assertEquals(emptyList(), sent, "none of these six must ever reach the engine: $sent")
    }

    @Test
    fun `a fingerprint-opened decoy is exactly as offline as a PIN-opened one`() = runTest {
        val c = decoyContainer()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        assertEquals(Route.Locked, c.chatListOrGate())

        // Simulates `AppLockBiometricResult.Matched` resolving to `AppLockFingerprintResult
        // .Matched(Decoy)` and the lock screen calling the one entry point both paths share.
        c.enterUnlocked(AppLockSlot.Decoy)
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) { c.lockState.first { it == LockState.Decoy } }
        }

        var threw: Throwable? = null
        try {
            c.api.devices()
        } catch (e: Throwable) {
            threw = e
        }
        assertIs<UnreachableHostException>(threw, "a finger-opened decoy must be refused identically to a PIN-opened one")
        assertEquals(emptyList(), sent)
        assertTrue(c.appLock.isQuietInStore(), "al_quiet must be set on the finger path too")
    }

    @Test
    fun `a message queued under decoy stays queued, and neither the route nor the session moves`() = runTest {
        val c = decoyContainer()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = "cid1", type = "dm", title = "cid1", avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = 0, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
            )
        }
        enterDecoy(c)

        c.messages.send("cid1", "does this ever leave the device")

        assertTrue(c.outbox.hasQueued(), "seed check: the row is actually queued")
        // An explicit drain, as WorkManager's OutboxWorker runs one, plus real time for any
        // in-process drain the send woke. A running sender would POST here —
        // `AppLockTransitionTest`'s relock-from-decoy case is the same drain doing exactly
        // that once the sender is restarted.
        c.sender.drainOnce()
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(300) }

        assertTrue(c.outbox.hasQueued(), "still queued — the sender was stopped on decoy entry and never restarted")
        assertIs<Route.Decoy>(c.route.value, "a refusal must never look like a 401 and route to Auth")
        assertTrue(c.session.peek() != null, "and must never look like a terminal failure that clears the session")
        assertEquals(
            emptyList(),
            sent.filter {
                !it.contains("/config")
            },
            "nothing but the admitted /config traffic may have gone out: $sent",
        )
    }

    @Test
    fun `a real (non-decoy) session is unaffected`() = runTest {
        val c = decoyContainer()
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        // Never armed a lock: LockState stays Off, the guard's `isDecoy()` reads false.
        assertFalse(c.appLock.isArmed())

        var threw: Throwable? = null
        try {
            c.api.devices()
        } catch (e: Throwable) {
            threw = e
        }

        // The mock handler answers everything but /config with a 500, which DOES reach
        // `classify()` — the falsifying control that the guard is decoy-gated and not a
        // blanket refusal.
        assertIs<SkeinApiException>(threw, "an ordinary (non-decoy) call must reach the engine and get an ordinary HTTP failure")
        assertTrue(sent.any { it == "GET /api/v1/devices" }, "the request must actually have been sent: $sent")
    }
}
