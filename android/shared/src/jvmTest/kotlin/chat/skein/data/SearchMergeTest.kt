package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.search.SearchQuery
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The hybrid merge: one row per message, the local row wins, recency order — and, just as
 * importantly, what the sequence of emissions looks like while the two halves arrive at
 * different speeds.
 *
 * Two levels, deliberately:
 *
 * * [SearchRepository.merge] is pure, so the dedupe/precedence/ordering rules are asserted on
 *   it directly. A rule that can be stated as a function of two lists should be tested as one.
 */
class SearchMergeTest {

    // --- the merge rules, on the pure function --------------------------------

    /**
     * The same message from both executors is one row, and it is the local one.
     *
     * The local row carries `seq` (which jump-to-message needs) and `local_id` (which the
     * conversation screen is keyed on); the server row carries neither, so preferring it would
     * render a hit the device demonstrably holds as one it does not — the muted "not on this
     * device yet" affordance, on a message that is right there.
     */
    @Test
    fun `one message from both executors is one row, and the local one wins`() {
        val merged = SearchRepository.merge(
            local = listOf(hit(key = "srv-1", localId = "srv-1", serverId = "srv-1", seq = 4, createdAt = 100)),
            server = listOf(hit(key = "srv-1", serverId = "srv-1", createdAt = 100)),
        )

        assertEquals(1, merged.size, "deduplicated on serverId ?: localId")
        assertEquals(4L, merged.single().seq, "the local row wins BECAUSE it carries seq — that is the whole reason")
        assertEquals("srv-1", merged.single().localId)
    }

    /**
     * A pending local row cannot collide in the other direction. Its key is its `local_id`,
     * because it has no `server_id` — which means the server has not acknowledged it and
     * therefore cannot possibly be returning it. That is an assertion about the data, not a
     * branch: there is no `if` in `merge` that could be taken wrongly here.
     */
    @Test
    fun `a pending local row with no server id never collides with anything`() {
        val merged = SearchRepository.merge(
            local = listOf(hit(key = "client-uuid", localId = "client-uuid", createdAt = 200)),
            server = listOf(hit(key = "srv-1", serverId = "srv-1", createdAt = 100)),
        )

        assertEquals(listOf("client-uuid", "srv-1"), merged.map { it.key }, "two distinct messages stay two rows")
        assertNull(merged.first().serverId, "and the pending one is still pending")
    }

    /**
     * Recency across both sources, recomputed on every emission — so a server-only row takes
     * its position by `createdAt` among rows already shown, exactly as though it had been
     * there from the start, rather than being appended because it arrived later.
     *
     * The `key` tie-break is display determinism only. It is not a cursor and nothing pages by
     * it; it exists so two rows sharing a millisecond cannot swap places between emissions and
     * move out from under a tap.
     */
    @Test
    fun `ordering is createdAt descending across both sources, with a deterministic tie-break`() {
        val merged = SearchRepository.merge(
            local = listOf(hit("a", createdAt = 300), hit("c", createdAt = 100)),
            server = listOf(hit("b", createdAt = 200), hit("z", createdAt = 100)),
        )

        assertEquals(listOf("a", "b", "z", "c"), merged.map { it.key }, "interleaved by recency, ties broken by key descending")
    }

    // --- the arrival rules, on the real Flow -----------------------------------

    /**
     * The list only ever grows under the user.
     *
     * Two local rows are on screen at typing speed; the server then answers with those same two
     * (by `server_id`) plus one the device does not hold.
     */
    @Test
    fun `a late server answer adds rows without emptying the list or reordering what is on screen`() = runTest {
        val platform = TestPlatform()
        val c = signedIn(platform)
        c.seedHeld("srv-1", seq = 1, at = "2026-08-09T10:00:01.000Z", body = "an aubergine risotto")
        c.seedHeld("srv-3", seq = 3, at = "2026-08-09T10:00:03.000Z", body = "another aubergine dish")
        // Late means after the local half is on screen, so the server waits for that.
        val localShown = CompletableDeferred<Unit>()
        platform.handler = {
            localShown.await()
            json(RESULTS)
        }

        val emissions = c.collectHits(untilSize = 3) { localShown.complete(Unit) }

        assertTrue(emissions.first().isNotEmpty(), "the local half answers first, at typing speed")
        assertEquals(listOf("srv-3", "srv-1"), emissions.first().map { it.key }, "and it is the local half alone")
        assertTrue(
            emissions.none { it.isEmpty() },
            "nothing resets to empty while the server is consulted — the list only ever grows under the user",
        )

        val final = emissions.last()
        assertEquals(listOf("srv-3", "srv-2", "srv-1"), final.map { it.key }, "the server-only row lands by recency, not at the end")
        assertEquals(
            listOf("srv-3", "srv-1"),
            final.filter { it.localId != null }.map { it.key },
            "and the two rows already on screen keep their relative order",
        )

        val held = final.single { it.key == "srv-1" }
        assertEquals(1L, held.seq, "a row both halves returned renders as held, because the local one won")
        val serverOnly = final.single { it.key == "srv-2" }
        assertNull(serverOnly.seq, "a server-only row carries no seq — which IS 'not on this device yet'")
        assertNull(serverOnly.localId)
        assertEquals(CID, serverOnly.conversationId, "its conversation comes from the wrapper, as it does on every other path")
    }

    /**
     * A failed server call is silent and leaves the local list standing.
     *
     * The local half is already rendered and correct as far as it goes; a red banner over a
     * working list would teach users to distrust a feature that is working. What must not
     * happen is the failure propagating as an exception (which would cancel the collection and
     * take the local half down with it) or as an empty list replacing the rows on screen.
     */
    @Test
    fun `a failed server call leaves the local results standing`() = runTest {
        val platform = TestPlatform()
        val c = signedIn(platform)
        c.seedHeld("srv-1", seq = 1, at = "2026-08-09T10:00:01.000Z", body = "an aubergine risotto")
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }

        val emissions = c.collectHits(untilSize = 1)

        assertEquals(listOf("srv-1"), emissions.last().map { it.key }, "the local half survives a failed server half intact")
        assertTrue(emissions.none { it.isEmpty() }, "and a failure never blanks the list")
        // The one direct assertion on `remote` itself: it returns empty rather than throwing,
        // so a caller can never accidentally propagate a failed read into a cancelled Flow.
        assertEquals(
            emptyList(),
            withContext(Dispatchers.Default) { c.search.remote(SearchQuery(terms = listOf("auberg"))) },
            "remote() absorbs the failure — it is a failed READ whose local half is already on screen",
        )
    }

    // --- fixtures ---------------------------------------------------------------

    private fun hit(key: String, localId: String? = null, serverId: String? = null, seq: Long? = null, createdAt: Long? = null) =
        SearchHit(key = key, conversationId = CID, localId = localId, serverId = serverId, seq = seq, createdAt = createdAt)

    private suspend fun signedIn(platform: TestPlatform): AppContainer =
        AppContainer(platform).also { it.session.save(token = "t", userId = "me", deviceId = "d1") }

    private suspend fun AppContainer.seedHeld(id: String, seq: Long, at: String, body: String) = messages.applyServerMessages(
        CID,
        listOf(WireMessage(id = id, senderId = "peer", seq = seq, rev = seq, type = "text", body = body, createdAt = at)),
    )

    /**
     * Every emission of the real [SearchRepository.hits] until the merged list reaches
     * [untilSize], on real dispatchers.
     *
     * Real dispatchers rather than a virtual clock for the reason `SearchPolicyTest`'s header
     * records from the other direction: Ktor's engine hops off the test dispatcher, so a
     * merged list assembled across the transport cannot be driven by `advanceUntilIdle`. The
     * intent carries `submit = true` so the 300 ms idle wait — which *is* asserted on a
     * virtual clock, there — is simply not in the way here.
     */
    private suspend fun AppContainer.collectHits(untilSize: Int, onEmission: () -> Unit = {}): List<List<SearchHit>> =
        withContext(Dispatchers.Default) {
            val intents = MutableStateFlow(SearchIntent(SearchQuery(terms = listOf("auberg")), submit = true))
            val emissions = mutableListOf<List<SearchHit>>()
            val collector = launch {
                search.hits(intents).collect {
                    emissions += it
                    onEmission()
                }
            }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) { while (emissions.lastOrNull()?.size != untilSize) delay(POLL_MS) }
                assertNotNull(emissions.firstOrNull(), "the local half must emit before anything else")
                emissions.toList()
            } finally {
                collector.cancel()
            }
        }

    private fun MockRequestHandleScope.json(body: String) = respond(
        content = body,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L

        /**
         * Both held rows plus `srv-2`, which this device does not hold — the server half doing
         * exactly its job. Ordered newest-first as the endpoint orders it, so the merge's own
         * sort is doing the interleaving rather than inheriting it.
         */
        val RESULTS = """
            {
              "results": [
                {"cid":"conv1","message":{"id":"srv-3","sender_id":"peer","seq":3,"rev":3,"type":"text",
                 "body":"another aubergine dish","created_at":"2026-08-09T10:00:03.000Z"}},
                {"cid":"conv1","message":{"id":"srv-2","sender_id":"peer","seq":2,"rev":2,"type":"text",
                 "body":"an aubergine gratin","created_at":"2026-08-09T10:00:02.000Z"}},
                {"cid":"conv1","message":{"id":"srv-1","sender_id":"peer","seq":1,"rev":1,"type":"text",
                 "body":"an aubergine risotto","created_at":"2026-08-09T10:00:01.000Z"}}
              ],
              "next_cursor": "srv-1",
              "has_more": false
            }
        """.trimIndent()
    }
}
