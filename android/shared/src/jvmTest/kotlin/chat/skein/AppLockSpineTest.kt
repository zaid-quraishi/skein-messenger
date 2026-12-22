package chat.skein

import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AppLockSpineTest {

    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun cleanup() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun awaitLockState(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == expected } } }

    /**
     * [AppContainerTriggersTest]'s own tolerance, not exact equality — its own docblock
     * explains why: `socket.connect()` starts a REAL reconnect-loop coroutine against
     * `TestPlatform`'s refusing engine, and that loop's own state (still negotiating, or
     * exited and about to be relaunched) is a genuine race against real dispatchers,
     * independent of the once-flag. One socket job's worth of churn per EXTRA real unlock is
     * the most that source can ever contribute; the bug this fences produces a full second
     * copy of the four permanent collectors per relapse — four more, not one — so a generous
     * per-cycle allowance of 1 still catches it.
     */
    @Test
    fun `real then relock then real then relock then real, in one process, never doubles the trigger set`() = runTest {
        val c = AppContainer(TestPlatform()).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")

        c.chatListOrGate()
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(SETTLE_MS) }
        val afterFirstReal = c.appScope.coroutineContext[Job]!!.children.count()
        assertTrue(afterFirstReal > 0, "seed check: observeTriggers() actually armed something")

        c.relock()
        awaitLockState(c, LockState.Locked)
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(SETTLE_MS) }
        val afterSecondReal = c.appScope.coroutineContext[Job]!!.children.count()

        c.relock()
        awaitLockState(c, LockState.Locked)
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(SETTLE_MS) }
        val afterThirdReal = c.appScope.coroutineContext[Job]!!.children.count()

        assertTrue(
            afterSecondReal <= afterFirstReal + 1,
            "a second real unlock attached more than one job's worth of churn — the signature of a duplicated collector set: $afterFirstReal -> $afterSecondReal",
        )
        assertTrue(
            afterThirdReal <= afterFirstReal + 2,
            "nor a third: $afterFirstReal -> $afterThirdReal",
        )
    }

    /**
     * How many collectors apply the socket's frames: the subscribers of its event flow, read
     * through reflection so production keeps no seam for it.
     */
    private fun AppContainer.frameCollectors(): kotlinx.coroutines.flow.StateFlow<Int> {
        val field = chat.skein.net.SkeinSocket::class.java.getDeclaredField("_events").apply { isAccessible = true }
        return (field.get(socket) as kotlinx.coroutines.flow.MutableSharedFlow<*>).subscriptionCount
    }

    /**
     * One real unlock, waited out by what it does rather than by a delay (the flake this
     * replaced slept 500 ms and hoped). `lockState` turns `Real` before `resumeSpine()` runs;
     * the spine's last write is the cold-start sync's `last_sync_at`, stamped with the
     * platform's virtual clock, which this round moves on first so its stamp is its own.
     * `observeTriggers()` follows it synchronously, and the frame collector it arms is then
     * awaited by its subscription.
     */
    private suspend fun realUnlock(c: AppContainer, platform: TestPlatform, round: Int) {
        if (round > 0) {
            c.relock()
            awaitLockState(c, LockState.Locked)
        }
        platform.clock.advanceBy(ROUND_MS)
        val stamp = platform.clock.nowMillis().toString()
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        withContext(Dispatchers.Default) {
            withTimeout(WAIT) {
                while (c.session.get(chat.skein.data.SyncKeys.LAST_SYNC_AT) != stamp) kotlinx.coroutines.delay(POLL_MS)
                c.frameCollectors().first { it >= 1 }
            }
        }
    }

    /**
     * The observable the job count stands in for: after three real unlocks in one process, one
     * frame from the socket is applied once and posts one notification. A second set of
     * collectors would apply it twice and post twice. The seed check is that it is applied and
     * posted at all, so the count cannot be zero by accident.
     *
     * Every wait is on an event: each round's spine is awaited by its sync stamp and the
     * collector's subscription, the frame by the row and the post it makes.
     */
    @Test
    fun `after three real unlocks one frame is applied once and posts once`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        val posts = java.util.concurrent.atomic.AtomicInteger()
        c.notifier = object : chat.skein.platform.Notifier {
            override suspend fun postFor(conversationId: String) {
                posts.incrementAndGet()
            }
            override suspend fun clear(conversationIds: Collection<String>) = Unit
            override fun clearAll() = Unit
            override fun enterConversation(conversationId: String): Any = Unit
            override fun leaveConversation(token: Any) = Unit
        }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.chatListOrGate()
        repeat(3) { round -> realUnlock(c, platform, round) }
        assertEquals(1, c.frameCollectors().value, "one collector applies the socket's frames after three real unlocks")

        val frame = chat.skein.net.WireMessage(
            id = "srv-1",
            senderId = "peer",
            seq = 1L,
            rev = 1L,
            type = "text",
            body = "one frame",
            createdAt = "2026-09-22T10:00:01.000Z",
        )
        c.socket.deliver(chat.skein.net.SocketEvent.MsgNew("cid1", frame))
        val stored = withContext(Dispatchers.Default) {
            withTimeout(WAIT) {
                var rows = emptyList<Any>()
                while (rows.isEmpty() || posts.get() == 0) {
                    kotlinx.coroutines.delay(POLL_MS)
                    rows = c.write.write { c.db.messageQueries.messagePage("cid1", Long.MAX_VALUE, 10).executeAsList() }
                }
                rows
            }
        }

        assertEquals(1, stored.size, "seed check: the frame was applied")
        assertEquals(1, posts.get(), "one frame, one notification — not one per earlier unlock")
        assertEquals(1, c.frameCollectors().value, "and still one collector")
    }

    @Test
    fun `real then relock then decoy stops the sender, disconnects the socket, and forgets the stories snapshot`() = runTest {
        val platform = TestPlatform().also {
            it.handler = { request ->
                if (request.url.encodedPath.endsWith("/stories") && request.method == io.ktor.http.HttpMethod.Get) {
                    respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                } else {
                    respondError(HttpStatusCode.OK)
                }
            }
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "u1", deviceId = "d1")
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")

        c.chatListOrGate()
        c.unlock("111111")
        awaitLockState(c, LockState.Real)
        c.stories.refresh()
        assertTrue(c.stories.snapshot.value != null, "seed check: the real session actually fetched a snapshot")

        c.relock()
        awaitLockState(c, LockState.Locked)
        c.unlock("222222")
        awaitLockState(c, LockState.Decoy)

        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(SETTLE_MS) }
        assertEquals(false, c.socket.wantedNow, "the decoy must never want a socket")
        assertNull(c.stories.snapshot.value, "a real session's story strip must not survive into the decoy that follows it")

        // The sender is STOPPED, not merely refused: a running sender would try the queued row,
        // the guard would refuse it as I/O, and the row would carry an attempt and a backoff. A
        // stopped one never picks it up.
        val clientId = c.messages.send("cid1", "queued in the real session's outbox")
        c.sender.drainOnce()
        withContext(Dispatchers.Default) { kotlinx.coroutines.delay(SETTLE_MS) }
        val row = c.write.write { c.db.outboxQueries.byClientIdAndOp(clientId, chat.skein.net.OpType.MSG_SEND).executeAsOne() }
        assertEquals(0L, row.attempts, "a stopped sender spends no attempt on a request the guard would refuse")
    }

    private companion object {
        /**
         * Real time, not virtual — `resumeSpine()`'s tail (including `observeTriggers()`) runs
         * inside the `appScope.launch` `unlock()` itself only DISPATCHES, so `lockState`
         * flipping to `Real` — set BEFORE `resumeSpine()` runs, `enterUnlocked`'s own body —
         * is not proof the tail has finished; this gives it room to.
         */
        const val SETTLE_MS = 500L

        /** A bound for a failure message, not a pace: every wait above ends on its event. */
        val WAIT = 30.seconds
        const val POLL_MS = 5L

        /** Each round's clock step, so its sync stamp is its own. */
        const val ROUND_MS = 1_000L
    }
}
