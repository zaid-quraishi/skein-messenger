package chat.skein.data

import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.search.SearchQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SearchFlowInvalidationTest {

    /**
     * A matching message arriving through `upsertFromServer` while the Flow is open re-emits —
     * the local half of search staying live under a socket frame or a sync batch.
     *
     * The first emission is asserted empty on purpose: it pins that what follows is a genuine
     * *second* emission caused by the write, rather than a slow first one that happened to
     * include the row.
     */
    @Test
    fun `a message arriving through the ordinary upsert path re-emits the open search Flow`() = runTest {
        val c = signedIn()

        val emissions = c.watch("auberg") {
            c.seed("srv-1", seq = 1, body = "an aubergine risotto")
        }

        assertEquals(emptyList(), emissions.first(), "the store is empty when the screen opens")
        assertTrue(emissions.size >= 2, "the write must produce a NEW emission — this is the JOIN message doing its job")
        assertEquals(listOf("srv-1"), emissions.last().map { it.localId }, "and the arriving row is in it")
    }

    /**
     * The same fence from the direction that a reader is most likely to argue away: an edit
     * through the ordinary apply path re-emits with the edited body.
     *
     * This assertion exists because the join cannot be removed in a test to prove what its
     * removal would cost — so what is asserted instead is the behaviour the join buys. An edit
     * writes only `message.body`; the index change is the trigger's, and the trigger's write is
     * exactly the one SQLDelight cannot see. If the local half were reading `message_fts`
     * alone, a user watching their search results while a message was edited would keep seeing
     * the row matched under its old text, indefinitely.
     */
    @Test
    fun `an edit through the ordinary apply path re-emits with the edited body`() = runTest {
        val c = signedIn()
        c.seed("srv-1", seq = 1, body = "an aubergine risotto")

        val gone = c.watch("auberg") { c.write.write { c.db.messageQueries.applyEdit("a courgette risotto", 2_000, 3, "srv-1") } }
        assertEquals(listOf("srv-1"), gone.first().map { it.localId }, "the row is on screen before the edit")
        assertEquals(emptyList(), gone.last(), "and the edit re-emits the query WITHOUT it")

        // The other half of the same edit, on a Flow opened for the new word: it appears.
        val arrived = c.watch("courg") { c.write.write { c.db.messageQueries.applyEdit("a courgette gratin", 3_000, 4, "srv-1") } }
        assertEquals(listOf("srv-1"), arrived.last().map { it.localId }, "the edited body is what the live query now matches")
        assertEquals("a courgette gratin", arrived.last().single().body, "carrying the edited text, not the text it was opened on")
    }

    // --- fixtures ---------------------------------------------------------------

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = "me", deviceId = "d1") }

    private suspend fun AppContainer.seed(id: String, seq: Long, body: String) = messages.applyServerMessages(
        CID,
        listOf(
            WireMessage(
                id = id,
                senderId = "peer",
                seq = seq,
                rev = seq,
                type = "text",
                body = body,
                createdAt = "2026-08-09T10:00:0$seq.000Z",
            ),
        ),
    )

    /**
     * Holds `localFlow` open across [write], and returns every emission.
     *
     * Real dispatchers: SQLDelight's notifier and `mapToList(Dispatchers.IO)` are not governed
     * by a virtual clock, so `advanceUntilIdle` would return while the re-emission was still
     * in flight — the same reason `CreateGroupViewModelTest` records for the ViewModel flows.
     *
     * The write is only issued after the first emission has been observed, which is what makes
     * "the Flow re-emitted" a claim about invalidation rather than a race with the initial
     * query.
     */
    private suspend fun AppContainer.watch(term: String, write: suspend () -> Unit): List<List<SearchHit>> =
        withContext(Dispatchers.Default) {
            val emissions = mutableListOf<List<SearchHit>>()
            val collector = launch { search.localFlow(SearchQuery(terms = listOf(term))).collect { emissions += it } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) { while (emissions.isEmpty()) delay(POLL_MS) }
                val before = emissions.size
                write()
                withTimeout(AWAIT_TIMEOUT_MS) { while (emissions.size == before) delay(POLL_MS) }
                emissions.toList()
            } finally {
                collector.cancel()
            }
        }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
    }
}
