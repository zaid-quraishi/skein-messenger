package chat.skein

import chat.skein.data.AppLockSlot
import chat.skein.data.SyncKeys
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockTransitionTest {

    private val booted = mutableListOf<AppContainer>()
    private val sent = ConcurrentLinkedQueue<String>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private fun container(platform: TestPlatform = TestPlatform()): AppContainer {
        // Every request fails transiently: what these tests count is whether a request was
        // ATTEMPTED at all, and a 503 keeps a queued row queued for the next attempt.
        platform.handler = { request ->
            sent += "${request.method.value} ${request.url.encodedPath}"
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        return AppContainer(platform).also { booted += it }
    }

    private suspend fun awaitLockState(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == expected } } }

    /**
     * Gives the `appScope` launches a real chance to run, so a negative assertion can fail.
     */
    private suspend fun settle() = withContext(Dispatchers.Default) { delay(SETTLE_MS) }

    private suspend fun armed(c: AppContainer, decoy: Boolean = true) {
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        if (decoy) c.appLock.setDecoy("222222")
    }

    private suspend fun seedConversation(c: AppContainer) = c.write.write {
        c.db.conversationQueries.upsertConversation(
            id = "cid1", type = "dm", title = "cid1", avatarUrl = null, lastSeq = 0, lastRev = 0,
            lastMessageAt = 0, preview = null, senderId = null, memberCount = null,
            minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
            disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
        )
    }

    @Test
    fun `a PIN match and a fingerprint match racing from Locked open exactly one session`() = runTest {
        repeat(RACE_ROUNDS) { round ->
            val c = container()
            armed(c)
            c.boot()
            assertEquals(Route.Locked, c.route.value)

            withContext(Dispatchers.Default) {
                val a = launch { c.enterUnlocked(AppLockSlot.Real) }
                val b = launch { c.enterUnlocked(AppLockSlot.Decoy) }
                a.join()
                b.join()
            }
            settle()

            when (c.lockState.value) {
                LockState.Real -> {
                    assertNull(c.session.get(SyncKeys.AL_QUIET), "round $round: a real session must never be left duress-quiet")
                    assertEquals(Route.ChatList, c.route.value, "round $round")
                }

                LockState.Decoy -> {
                    assertEquals("1", c.session.get(SyncKeys.AL_QUIET), "round $round")
                    assertFalse(c.socket.wantedNow, "round $round: a decoy must never be left with a wanted socket")
                    assertIs<Route.Decoy>(c.route.value, "round $round")
                }

                else -> error("round $round: one of the two entries must have opened a session, got ${c.lockState.value}")
            }
            c.appScope.cancel()
        }
    }

    @Test
    fun `an ON_START that beats boot on an armed install connects nothing`() = runTest {
        val c = container()
        armed(c, decoy = false)
        assertEquals(Route.Loading, c.route.value, "seed check: boot has not decided anything yet")

        c.onForegrounded() // ProcessLifecycleOwner's ON_START, before the not-awaited boot()
        settle()
        c.boot()
        settle()

        assertEquals(Route.Locked, c.route.value)
        assertFalse(c.socket.wantedNow, "a socket connected before the gate decided would stay up under the lock screen")
        assertTrue(sent.none { it.contains("/sync") || it.contains("/conversations") }, "and nothing may have synced: $sent")
    }

    @Test
    fun `entering the decoy quiesces a socket and a stories snapshot it did not start`() = runTest {
        val c = container()
        armed(c)
        c.boot()
        c.socket.connect() // however it got there, a socket is up while Locked
        assertTrue(c.socket.wantedNow, "seed check")

        c.unlock("222222")
        awaitLockState(c, LockState.Decoy)

        assertFalse(c.socket.wantedNow, "entering the decoy runs the relock quiesce, it does not assume it")
        assertNull(c.stories.snapshot.value)
    }

    @Test
    fun `resumeSpine run while not unlocked connects no socket`() = runTest {
        val c = container()
        armed(c)
        c.boot()
        assertEquals(LockState.Locked, c.lockState.value)

        c.resumeSpine() // what a real unlock racing a relock would run after the relock landed

        assertFalse(c.socket.wantedNow, "the spine may only run for Off or Real")
    }

    @Test
    fun `relocking a real session leaves the sender running, so Locked still drains the owner's queued send`() = runTest {
        val c = container()
        armed(c)
        seedConversation(c)
        c.chatListOrGate()
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        settle()

        c.relock()
        assertEquals(LockState.Locked, c.lockState.value)
        c.messages.send("cid1", "sent before the relock, on a weak network")
        sent.clear()
        c.sender.drainOnce()

        assertTrue(sent.any { it.startsWith("POST") && it.endsWith("/messages") }, "Locked refuses nothing and drains: $sent")
    }

    @Test
    fun `relocking from the decoy restarts the sender the decoy stopped`() = runTest {
        val c = container()
        armed(c)
        seedConversation(c)
        c.boot()
        c.unlock("222222")
        awaitLockState(c, LockState.Decoy)
        c.messages.send("cid1", "queued by the owner earlier")

        c.relock()
        sent.clear()
        c.sender.drainOnce()

        assertTrue(sent.any { it.startsWith("POST") && it.endsWith("/messages") }, "back to Locked, the owner's queue drains again: $sent")
    }

    @Test
    fun `an unlock that completes after the app left the foreground relocks at once under Immediately`() = runTest {
        val c = container()
        armed(c)
        c.boot()
        c.onBackgrounded() // the owner gave up waiting and pressed Home

        // Entered directly rather than through `unlock`, which only launches this: the state is
        // Locked before the entry as well as after the relock, so waiting for Locked could be
        // satisfied before anything had happened.
        c.enterUnlocked(AppLockSlot.Real)

        assertEquals(LockState.Locked, c.lockState.value, "a session opened with nobody present must not be waiting on the next ON_START")
        assertEquals(Route.Locked, c.route.value)
    }

    @Test
    fun `a decoy after a real session does not show that session's policy notice`() = runTest {
        val platform = TestPlatform()
        val c = container(platform)
        platform.handler = { request ->
            if (request.method.value == "GET" && request.url.encodedPath.endsWith("/conversations")) {
                respond(
                    """{"conversations":[],"users":[],"removed":[],"badge":0,"policy_version":2}""",
                    HttpStatusCode.OK,
                    io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        armed(c)
        c.boot()
        c.enterUnlocked(AppLockSlot.Real)
        c.syncEngine.refreshConversations()
        assertEquals(2, c.syncEngine.policyNotice.value, "seed check: the real session was shown the notice")

        c.relock()
        c.enterUnlocked(AppLockSlot.Decoy)
        awaitLockState(c, LockState.Decoy)

        assertNull(c.syncEngine.policyNotice.value, "the decoy must not show the real session's policy notice")
    }

    private companion object {
        const val RACE_ROUNDS = 8
        const val SETTLE_MS = 400L
    }
}
