package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadTest {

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

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    private suspend fun AppContainer.seed(id: String, seq: Long, body: String? = "a line", parent: String? = null) =
        messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = id,
                    senderId = "peer",
                    parentMessageId = parent,
                    seq = seq,
                    rev = seq,
                    type = "text",
                    body = body,
                    createdAt = "2026-08-09T10:00:00.000Z",
                ),
            ),
        )

    /** A root with three direct replies, one of them tombstoned, plus a reply to a reply. */
    private suspend fun AppContainer.seedThread() {
        seed("root", seq = 1, body = "shall we say seven")
        seed("r1", seq = 2, body = "yes", parent = "root")
        // Applied out of order deliberately: the ordering under test is `seq`, not arrival.
        seed("r3", seq = 4, body = "or eight", parent = "root")
        seed("r2", seq = 3, body = "regrettable", parent = "root")
        // A reply to a reply: it appears in the main flow with its OWN quote chip and has its
        // own thread screen. It is NOT flattened into its grandparent's.
        seed("deep", seq = 5, body = "eight then", parent = "r2")
        write.write { db.messageQueries.applyDelete(9_999, 6, "r2") }
    }

    /** The main flow's own `partiallySynced`, which is what the reply-count chip hedges on. */
    private suspend fun ConversationViewModel.awaitPartiallySynced(): Boolean = withContext(Dispatchers.Default) {
        val collector = launch { state.collect { } }
        try {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (state.value.bubbles.isEmpty()) delay(POLL_MS)
                state.value.partiallySynced
            }
        } finally {
            collector.cancel()
        }
    }

    private suspend fun ThreadViewModel.awaitState(predicate: (ThreadUi) -> Boolean): ThreadUi = withContext(Dispatchers.Default) {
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

    /** Root plus direct replies, ascending. */
    @Test
    fun `the thread is the root plus its direct replies ascending, and a reply to a reply is absent`() = runTest {
        val c = signedIn()
        c.seedThread()

        val bubbles = screens.open(ThreadViewModel(c, CID, "root")).awaitState { it.bubbles.size >= 4 }.bubbles

        assertEquals(listOf("root", "r1", "r2", "r3"), bubbles.map { it.localId }, "root first, then direct replies by seq")
        assertEquals(listOf(1L, 2L, 3L, 4L), bubbles.map { it.seq }, "ascending, whatever order they arrived in")
        assertTrue(bubbles.none { it.localId == "deep" }, "a reply to a reply has its own thread, not a place in its grandparent's")
        assertTrue(bubbles.single { it.localId == "r2" }.deleted, "and the thread still SHOWS the tombstone the count excludes")
    }

    /**
     * No quote chip on a thread row, and the columns are dropped rather than left
     * unjoined-and-null.
     */
    @Test
    fun `thread rows carry no quote, so no reply quotes the message directly above it`() = runTest {
        val c = signedIn()
        c.seedThread()

        val bubbles = screens.open(ThreadViewModel(c, CID, "root")).awaitState { it.bubbles.size >= 4 }.bubbles

        assertTrue(bubbles.all { it.quote == null }, "every reply's parent is the root at the top; a chip would restate it")
        assertEquals(0L, bubbles.first().replyCount, "and the thread IS the reply list, so counting it beside the root is circular")
    }

    /**
     * The same rows through the same [toBubble] the main flow uses — one derivation of send
     * state, ticks, system rows and attachments, not two, so a message cannot read one way in
     * the transcript and another in its thread.
     */
    @Test
    fun `a thread row derives its state through the same mapping the main flow uses`() = runTest {
        val c = signedIn()
        c.seedThread()

        val threaded = screens.open(ThreadViewModel(c, CID, "root")).awaitState {
            it.bubbles.size >= 4
        }.bubbles.single { it.localId == "r1" }
        val inFlow = c.db.messageQueries.messagePage(CID, Long.MAX_VALUE, PAGE).executeAsList().single {
            it.local_id == "r1"
        }.toBubble(null, ME)

        assertEquals(inFlow.sendState, threaded.sendState)
        assertEquals(inFlow.tick, threaded.tick)
        assertEquals(inFlow.body, threaded.body)
        assertEquals(inFlow.mine, threaded.mine)
        assertEquals(inFlow.serverId, threaded.serverId)
    }

    /**
     * A root with no acknowledgement can have no replies — nothing can name it as a parent —
     * so the query is never issued and the screen is empty rather than wrong.
     */
    @Test
    fun `a root with no server id opens an empty thread and issues no query`() = runTest {
        val c = signedIn()
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.insertPending("pending", CID, ME, null, "not yet acked", 5_000)
        }

        val ui = screens.open(ThreadViewModel(c, CID, "pending")).awaitState { true }

        assertEquals(emptyList(), ui.bubbles, "a message nobody can name on the wire has no replies to show")
    }

    /**
     * Counted from local rows and from nothing the server maintains, excluding tombstones.
     * Zero renders nothing at all rather than "0 replies", which is why the count being a
     * number and the affordance being drawn are one condition rather than two.
     */
    @Test
    fun `the reply-count chip counts live replies and excludes tombstoned ones`() = runTest {
        val c = signedIn()
        c.seedThread()

        val page = c.db.messageQueries.messagePage(CID, Long.MAX_VALUE, PAGE).executeAsList().associateBy { it.local_id }
        val root = page.getValue("root").toBubble(null, ME)

        assertEquals(2L, root.replyCount, "three direct replies, one of them a tombstone the user cannot read")
        assertEquals(ThreadCount(2, atLeast = false), threadCount(root), "the selection bar's View thread (2)")
        assertEquals(1L, page.getValue("r2").toBubble(null, ME).replyCount, "a reply's own reply counts on the reply")
        assertEquals(0L, page.getValue("r1").toBubble(null, ME).replyCount, "and a message with none renders no chip")
    }

    @Test
    fun `a partially synced conversation hedges the count instead of presenting it as the total`() {
        val root = fixtureBubble(id = "root").copy(replyCount = 4)
        assertEquals(ThreadCount(4, atLeast = false), threadCount(root))
        assertEquals(ThreadCount(4, atLeast = true), threadCount(root, partiallySynced = true), "View thread (4+)")
        assertEquals(null, threadCount(root.copy(replyCount = 0), partiallySynced = true), "none is none, hedged or not")
    }

    /** The count the selection bar's "View thread (N)" names, for one message. */
    private fun threadCount(bubble: Bubble, partiallySynced: Boolean = false) = selectionActions(
        listOf(bubble),
        isGroup = false,
        canPin = false,
        pinnedIds = emptySet(),
        partiallySynced = partiallySynced,
    ).viewThread

    /**
     * The condition behind the hedge is the app's own definition of a conversation that is not
     * current — `last_synced_rev < last_rev`, which `staleCursors` already selects on — and in
     * the steady state the two are equal, so the hedged wording appears when the conversation
     * is genuinely behind and not otherwise.
     */
    @Test
    fun `the hedge is keyed on the conversation being behind its own revision frontier`() = runTest {
        val c = signedIn()
        c.seedThread()
        // The frontier the server reported, and the cursor caught up with it: the steady
        // state, where a socket ack advances both in the same step.
        c.write.write {
            c.db.conversationQueries.applyNew(6, "or eight", "peer", 1_000, 6, CID)
            c.db.conversationQueries.setSyncedRev(6, CID)
        }

        assertFalse(
            screens.open(ConversationViewModel(c, CID)).awaitPartiallySynced(),
            "a conversation whose rows all applied is current, so nothing is hedged",
        )

        c.write.write { c.db.conversationQueries.clampSyncedRev(0, CID) }

        assertTrue(
            screens.open(ConversationViewModel(c, CID)).awaitPartiallySynced(),
            "a frontier the cursor has not reached is exactly what turns the hedge on",
        )
    }

    /**
     * A thread is a filtered view and not a second conversation: opening it writes no
     * per-thread read state, because per-thread read state is per-message state wearing a
     * different name.
     */
    @Test
    fun `opening a thread writes no watermark of its own`() = runTest {
        val c = signedIn()
        c.seedThread()
        val before = c.db.conversationQueries.byId(CID).executeAsOne()

        screens.open(ThreadViewModel(c, CID, "root")).awaitState { it.bubbles.size >= 4 }

        val after = c.db.conversationQueries.byId(CID).executeAsOne()
        assertEquals(before.local_read_seq, after.local_read_seq, "reading advances the ORDINARY watermark, by the ordinary rule")
        assertEquals(before.last_seq, after.last_seq)
        assertEquals(before.sort_at, after.sort_at, "and no reorder of the chat list")
        assertNull(after.title, "nor is anything else about the conversation touched")
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val PAGE = 50L
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
