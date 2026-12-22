package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Jump-to-message, at ViewModel level against real SQLDelight rows and a scripted transport —
 * the same choice `ReactionBubbleTest` records, for the same reason: this project has no
 * Compose rig, and what the screen draws is decided entirely by the values asserted here.
 */
class SearchJumpTest {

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
     * Tapping a hit the device holds issues no request at all.
     *
     * `SearchHit.seq` is non-null exactly when this device holds the row, so the results
     * screen navigates with `jumpToSeq` and the ViewModel seeds its ceiling from it directly —
     * no lookup, no fetch, no wait. The window it opens contains the target with rows on both
     * sides, and the store is byte-for-byte what it was.
     *
     * The request count is asserted against a handler that fails everything: had the ViewModel
     * reached for the network, the count would be non-zero *and* the failure would be visible.
     */
    @Test
    fun `a jump to a row the device holds issues no request and writes nothing`() = runTest {
        val (c, _, calls) = seeded()
        val before = c.contiguity()

        val vm = screens.open(ConversationViewModel(c, CID, jumpToSeq = 3))
        val state = vm.awaitState { it.bubbles.isNotEmpty() }

        assertEquals(emptyList(), calls.toList(), "a held hit needs nothing from the server — the row is already here")
        assertEquals(3L, vm.jumpSeq.value, "the target is seeded straight from the route")
        assertFalse(vm.awaitsJump, "and nothing is being awaited")

        val window = state.bubbles.mapNotNull { it.seq }
        assertTrue(3L in window, "the window contains the target: $window")
        assertTrue(window.any { it > 3 } && window.any { it < 3 }, "with rows on both sides of it: $window")

        assertEquals(before, c.contiguity(), "the jump wrote nothing whatever — the held run is identical, not merely still valid")
        assertEquals(Contiguity(rows = 6, maxSeq = 6, minSeq = 1, distinctSeq = 6), before, "and it was contiguous to begin with")
    }

    /** Tapping a hit the device does not hold: one `syncConversation`, nothing blocking. */
    @Test
    fun `a jump to a row the device lacks drains once, renders at the newest meanwhile, and completes when the row lands`() = runTest {
        val (c, platform, calls) = seeded()
        val release = CompletableDeferred<Unit>()
        platform.handler = { request ->
            calls += request.url.encodedPath
            if (request.url.encodedPath.endsWith("/sync")) {
                release.await()
                json(DRAIN)
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
        // The conversation knows it is behind — `last_rev` past `last_synced_rev` is this
        // app's own definition of "not current", and what the note renders from.
        c.write.write { c.db.conversationQueries.applyBatchCounters(seq = 8, rev = 20, createdAt = 9_000, id = CID) }
        val before = c.contiguity()

        val vm = screens.open(ConversationViewModel(c, CID, jumpToServerId = "srv-8"))

        val whileDraining = vm.awaitState { it.bubbles.isNotEmpty() }
        assertTrue(vm.awaitsJump, "the screen knows the target has not arrived yet")
        assertNull(vm.jumpSeq.value, "and has nothing to scroll to")
        assertEquals(
            listOf(6L, 5L, 4L, 3L, 2L, 1L),
            whileDraining.bubbles.mapNotNull {
                it.seq
            },
            "so it shows the conversation at its newest",
        )
        assertTrue(whileDraining.partiallySynced, "with the one-line 'still catching up' note the flag already drove")

        release.complete(Unit)

        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (vm.jumpSeq.value == null) delay(POLL_MS) } }
        assertEquals(8L, vm.jumpSeq.value, "the jump completes when the row lands, with no second mechanism")
        assertEquals(
            1,
            calls.count { it.endsWith("/sync") },
            "exactly one syncConversation — and no `?around=`, no windowed fetch, no second history endpoint",
        )
        // The delivered receipt is `syncConversation`'s own tail, and it lands here
        // unmodified. That is the positive evidence for "the drain is the EXISTING function":
        // a bespoke fetch written for the jump would not have advanced a watermark.
        assertEquals(
            listOf("/api/v1/sync", "/api/v1/conversations/conv1/delivered"),
            calls.toList(),
            "the jump reuses syncConversation whole, tail included, rather than reimplementing its first half",
        )

        val after = c.contiguity()
        assertEquals(
            Contiguity(rows = 8, maxSeq = 8, minSeq = 1, distinctSeq = 8),
            after,
            "sync extended the run, and it is still contiguous",
        )
        assertEquals(before.minSeq, after.minSeq, "no island: history still starts at seq 1 and has no hole below the target")

        val landed = vm.awaitState { it.bubbles.any { bubble -> bubble.seq == 8L } }
        assertTrue(landed.bubbles.mapNotNull { it.seq }.containsAll(listOf(8L, 7L)), "and the drained rows are in the window")
    }

    /**
     * Leaving the conversation leaves nothing behind.
     *
     * A second ViewModel over the same container and the same conversation, constructed with no
     * jump arguments, is in ordinary mode: no target, nothing awaited, and the full newest page
     * including the pending row — which a jumped window excludes, since a pending row collapses
     * to the ceiling sentinel. That the pending row is back is the sharpest available evidence
     * that the ceiling did not outlive the screen that set it.
     */
    @Test
    fun `leaving a jumped conversation leaves no state behind for the next one`() = runTest {
        val (c, _, calls) = seeded()
        c.write.write { c.db.messageQueries.insertPending(PENDING, CID, ME, null, "still sending", 9_000) }

        val jumped = screens.open(ConversationViewModel(c, CID, jumpToSeq = 2))
        val jumpedState = jumped.awaitState { it.bubbles.isNotEmpty() }
        assertFalse(
            jumpedState.bubbles.any { it.localId == PENDING },
            "a jumped window excludes the pending row, because any finite ceiling is below its sentinel",
        )

        val fresh = screens.open(ConversationViewModel(c, CID))
        val freshState = fresh.awaitState { it.bubbles.isNotEmpty() }

        assertNull(fresh.jumpSeq.value, "no target survived the previous screen")
        assertFalse(fresh.awaitsJump)
        assertTrue(
            freshState.bubbles.any {
                it.localId == PENDING
            },
            "and the window is ordinary again — the ceiling did not outlive its ViewModel",
        )
        assertEquals(emptyList(), calls.toList(), "neither screen asked the server for anything")
    }

    /**
     * `releaseCeiling` — scrolling down past the top of a jumped window returns the screen to
     * ordinary mode, which is one comparison and one assignment rather than a second paging
     * state machine.
     *
     * Asserted through the pending row again: it is the row only the sentinel admits, so its
     * reappearance *is* "the window is the newest rows again". Called twice on purpose,
     * because the screen calls it whenever the newest row of the current window becomes
     * visible and in ordinary mode that must already be a no-op.
     */
    @Test
    fun `releaseCeiling returns a jumped window to ordinary mode and is a no-op afterwards`() = runTest {
        val (c, _, _) = seeded()
        c.write.write { c.db.messageQueries.insertPending(PENDING, CID, ME, null, "still sending", 9_000) }
        val vm = screens.open(ConversationViewModel(c, CID, jumpToSeq = 2))
        vm.awaitState { it.bubbles.isNotEmpty() }

        vm.releaseCeiling()
        val ordinary = vm.awaitState { state -> state.bubbles.any { it.localId == PENDING } }
        assertEquals(6L, ordinary.bubbles.mapNotNull { it.seq }.max(), "the window is the newest rows again")

        vm.releaseCeiling()
        val unchanged = vm.awaitState { state -> state.bubbles.any { it.localId == PENDING } }
        assertEquals(ordinary.bubbles.map { it.localId }, unchanged.bubbles.map { it.localId }, "and calling it again changes nothing")
    }

    // --- fixtures ---------------------------------------------------------------

    /** `localContiguityCheck`'s projection, per conversation, over acknowledged rows only. */
    private data class Contiguity(val rows: Int, val maxSeq: Long, val minSeq: Long, val distinctSeq: Int)

    private fun AppContainer.contiguity(): Contiguity {
        val seqs = db.messageQueries.messagePage(CID, Long.MAX_VALUE, 10_000).executeAsList().mapNotNull { it.seq }
        return Contiguity(rows = seqs.size, maxSeq = seqs.maxOrNull() ?: 0, minSeq = seqs.minOrNull() ?: 0, distinctSeq = seqs.toSet().size)
    }

    /**
     * Six acknowledged rows, `seq` 1..6, and a handler that refuses everything and records it.
     */
    private suspend fun seeded(): Rig {
        val platform = TestPlatform()
        val calls = ConcurrentLinkedQueue<String>()
        platform.handler = { request ->
            calls += request.url.encodedPath
            respondError(HttpStatusCode.NotImplemented)
        }
        val c = AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
        c.messages.applyServerMessages(
            CID,
            (1..6).map { seq ->
                WireMessage(
                    id = "srv-$seq",
                    senderId = "peer",
                    seq = seq.toLong(),
                    rev = seq.toLong(),
                    type = "text",
                    body = "message $seq",
                    createdAt = "2026-08-09T10:00:0$seq.000Z",
                )
            },
        )
        return Rig(c, platform, calls)
    }

    /**
     * The container, the platform whose handler a test may rescript, and every path requested.
     */
    private data class Rig(val c: AppContainer, val platform: TestPlatform, val calls: ConcurrentLinkedQueue<String>)

    /**
     * The ViewModel's state once [predicate] holds. A collector is launched because
     * `stateIn(WhileSubscribed)` starts nothing until somebody subscribes, and real
     * dispatchers are used for the reason `CreateGroupViewModelTest` records: half this flow
     * resumes on dispatchers a virtual clock does not govern.
     */
    private suspend fun ConversationViewModel.awaitState(predicate: (ConversationUi) -> Boolean): ConversationUi =
        withContext(Dispatchers.Default) {
            val collector = launch { state.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (!predicate(state.value)) delay(POLL_MS)
                    state.value
                }
            } finally {
                collector.cancel()
            }
        }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val PENDING = "client-pending"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L

        /** The two rows the drain delivers, continuing the run rather than islanding above it. */
        val DRAIN = """
            {
              "v": 1,
              "t": "sync.request",
              "d": {
                "server_time": "2026-08-09T10:00:20Z",
                "batches": [
                  {
                    "cid": "conv1",
                    "messages": [
                      {"id":"srv-7","sender_id":"peer","seq":7,"rev":7,"type":"text",
                       "body":"message 7","created_at":"2026-08-09T10:00:07.000Z"},
                      {"id":"srv-8","sender_id":"peer","seq":8,"rev":8,"type":"text",
                       "body":"message 8","created_at":"2026-08-09T10:00:08.000Z"}
                    ],
                    "last_rev": 20,
                    "last_seq": 8,
                    "has_more": false
                  }
                ]
              }
            }
        """.trimIndent()
    }
}
