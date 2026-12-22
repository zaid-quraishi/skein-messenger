package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.StarRepository
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.resources.Res
import chat.skein.resources.action_star
import chat.skein.resources.action_unstar
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The starring affordance and the jump behind the Starred screen, at value level against real
 * SQLDelight rows and a scripted transport — the same choice `ReactionBubbleTest` and
 * `SearchJumpTest` record, for the same reason: this project has no Compose rig, and what the
 * selection bar offers is decided entirely by the two values asserted here.
 */
class StarMenuTest {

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

    // --- the affordance ----------------------------------------------------

    /**
     * Neither a pending message nor a tombstone offers starring at all — and neither offers
     * anything else either, because `menuable()` gates selection itself and [selectionActions]
     * offers nothing when it is false.
     *
     * Hidden rather than disabled, on the member list's rule: an affordance that cannot work
     * should not be drawn. Both are refusals `StarRepository.star` makes anyway (asserted in
     * `StarOpsTest`); this is the affordance and that is the belt.
     */
    @Test
    fun `no starring affordance on a pending message or on a tombstone`() = runTest {
        val (_, c) = signedIn()
        c.seed()
        c.write.write { c.db.messageQueries.insertPending(PENDING, CID, ME, null, "not yet acked", 9_000) }
        c.write.write { c.db.messageQueries.applyDelete(9_999, 5, GONE) }

        val bubbles = c.bubbles().associateBy { it.localId }

        assertFalse(assertNotNull(bubbles[PENDING]).menuable(), "a pending message has no server identity to star")
        assertFalse(assertNotNull(bubbles[GONE]).menuable(), "a tombstone has nothing left to keep")
        assertTrue(assertNotNull(bubbles[MSG]).menuable(), "and an ordinary acknowledged message does offer the menu")
    }

    /**
     * Two gestures, not a toggle, and the label follows the local row rather than an
     * inference: a message this device has marked offers Unstar, one it has not offers Star.
     *
     * The whole round trip is asserted rather than the function in isolation — `star()` writes
     * the `starred` row, `messagePage`'s `LEFT JOIN starred` projects its one nullable column,
     * `toBubble` turns a null into `false`, and [selectionActions] words it. A join that
     * silently stopped projecting would leave this passing only if the assertion stopped at
     * the function.
     */
    @Test
    fun `the entry is Star or Unstar according to the local row`() = runTest {
        val (platform, c) = signedIn()
        c.seed()
        val quiet = c.quiet(platform)

        assertFalse(c.bubble(MSG).starred, "presence is the star, and there is no row yet")
        assertEquals(Res.string.action_star, c.bubble(MSG).starLabel())

        quiet.star(MSG, starred = true)

        assertTrue(c.bubble(MSG).starred, "the marker rides the join, optimistically, in the same commit as the queue row")
        assertEquals(Res.string.action_unstar, c.bubble(MSG).starLabel())
        assertEquals(Res.string.action_star, c.bubble(OTHER).starLabel(), "and it is per message, not per conversation")

        quiet.star(MSG, starred = false)

        assertFalse(c.bubble(MSG).starred, "an unstar is a DELETE — there is no tombstone row to leave behind")
        assertEquals(Res.string.action_star, c.bubble(MSG).starLabel())
    }

    // --- the jump ----------------------------------------------------------

    /**
     * A starred entry and a search result for the same message produce the identical route.
     *
     * Both screens hand `SkeinApp.kt` a [SearchResultRow] and both call the same expression on
     * it, so what actually has to hold is that the two rows agree in the three fields that
     * expression reads. They do because both lists are built from the same [SearchHit] type by
     * the same merge over the same local statement — which is the whole reason the Starred
     * screen was written as search's list with the query taken out rather than as a second
     * list.
     */
    @Test
    fun `a starred entry and a search hit for the same message jump identically`() = runTest {
        val (platform, c) = signedIn()
        c.seed()
        c.quiet(platform).star(MSG, starred = true)

        val starred = screens.open(StarredViewModel(c))
        val fromStarred = starred.awaitRow { it.rows.firstOrNull { row -> row.serverId == MSG } }

        val search = screens.open(SearchViewModel(c))
        search.onQueryChange("hello")
        val fromSearch = search.awaitSearchRow { it.messages.firstOrNull { row -> row.serverId == MSG } }

        assertEquals(fromSearch.conversationId, fromStarred.conversationId)
        assertEquals(fromSearch.seq, fromStarred.seq)
        assertEquals(fromSearch.serverId, fromStarred.serverId)
        assertEquals(fromSearch.route(), fromStarred.route(), "one jump, reached from two screens")
        assertEquals(ConversationRoute(CID, jumpToSeq = 1, jumpToServerId = null), fromStarred.route())
    }

    /**
     * A starred message this device does not hold is still reachable, and it is reached by
     * ordinary sync rather than by a window this screen fetches.
     *
     * The server half of the list produces the entry — it exists nowhere locally — so it
     * carries no `seq` and no `local_id`, and the route therefore names it by its server id.
     * The conversation's ViewModel drains to it through the existing `syncConversation` and
     * tells the user it is catching up; nothing here writes a message row, which is what keeps
     * local history contiguous.
     */
    @Test
    fun `a starred entry the device does not hold jumps by server id and writes no message row`() = runTest {
        val (_, c) = signedIn(starredBody = REMOTE_STARRED)
        c.seed()
        val before = c.messageIds()

        val vm = screens.open(StarredViewModel(c))
        vm.refresh()
        val row = vm.awaitRow { it.rows.firstOrNull { r -> r.serverId == UNHELD } }

        assertNull(row.seq, "no seq: this device does not hold the row, so there is no window to seed")
        assertFalse(row.heldHere)
        assertEquals(ConversationRoute(OTHER_CID, jumpToSeq = null, jumpToServerId = UNHELD), row.route())
        assertEquals(before, c.messageIds(), "the reconcile wrote no message row — the store is written by sync and nothing else")
    }

    /**
     * The reconcile's own job: the server's list is what carries a star made on another device
     * onto this device's bubbles.
     */
    @Test
    fun `opening the screen reconciles a star made on another device onto this one's bubbles`() = runTest {
        val (_, c) = signedIn(starredBody = REMOTE_STARRED)
        c.seed()
        assertFalse(c.bubble(OTHER).starred, "nothing local says this is starred")

        c.starred.reconcileStarred()

        assertTrue(c.bubble(OTHER).starred, "the server's list is the convergence, and it is the whole of it")
        assertFalse(c.bubble(MSG).starred, "a message the server did not list is untouched")
    }

    /**
     * A failed reconcile writes nothing and throws nothing: the local half is already on
     * screen and correct as far as it goes, so a banner over a working list would teach the
     * user to distrust a feature that is working.
     */
    @Test
    fun `a failed reconcile leaves the mirror alone`() = runTest {
        val (platform, c) = signedIn()
        c.seed()
        c.quiet(platform).star(MSG, starred = true)
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }

        assertEquals(emptyList(), c.starred.reconcileStarred())
        assertTrue(c.bubble(MSG).starred, "a dropped request is not evidence the user's mark is gone")
    }

    // --- fixtures ----------------------------------------------------------

    private fun SearchResultRow.route() =
        ConversationRoute(cid = conversationId, jumpToSeq = seq, jumpToServerId = if (seq == null) serverId else null)

    private suspend fun signedIn(starredBody: String = EMPTY_STARRED): Pair<TestPlatform, AppContainer> {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/starred")) {
                respond(starredBody, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
        val c = AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
        return platform to c
    }

    /**
     * The container's own repository with its wake recorded rather than performed, so a
     * background drain cannot consume the queue between an arrangement and an assertion.
     */
    private fun AppContainer.quiet(platform: TestPlatform): StarRepository =
        StarRepository(db, write, api, platform.clock, platform.outboxScheduler) { }

    /**
     * Three acknowledged rows: the one under test, a second in the same conversation, and one
     * that is then tombstoned.
     */
    private suspend fun AppContainer.seed() {
        messages.applyServerMessages(
            CID,
            listOf(MSG to "hello there", OTHER to "second message", GONE to "doomed").mapIndexed { i, (id, body) ->
                WireMessage(
                    id = id,
                    senderId = "peer",
                    seq = (i + 1).toLong(),
                    rev = (i + 1).toLong(),
                    type = "text",
                    body = body,
                    createdAt = "2026-08-09T10:00:0${i + 1}.000Z",
                )
            },
        )
    }

    private fun AppContainer.bubbles(): List<Bubble> =
        db.messageQueries.messagePage(CID, Long.MAX_VALUE, 100).executeAsList().map { it.toBubble(peer = null, me = ME) }

    private fun AppContainer.bubble(localId: String): Bubble = bubbles().single { it.localId == localId }

    /** What the selection bar would label Star for this one message. */
    private fun Bubble.starLabel() = selectionActions(listOf(this), isGroup = false, canPin = false, pinnedIds = emptySet()).star

    private fun AppContainer.messageIds(): List<String> =
        db.messageQueries.messagePage(CID, Long.MAX_VALUE, 100).executeAsList().map { it.local_id }.sorted()

    /**
     * The first row matching [pick], once one exists. A collector is launched because
     * `stateIn(WhileSubscribed)` starts nothing until somebody subscribes, and real
     * dispatchers are used for `SearchJumpTest`'s recorded reason: half this flow resumes on
     * dispatchers a virtual clock does not govern.
     */
    private suspend fun StarredViewModel.awaitRow(pick: (StarredUi) -> SearchResultRow?): SearchResultRow =
        withContext(Dispatchers.Default) {
            val collector = launch { ui.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    var row = pick(ui.value)
                    while (row == null) {
                        delay(POLL_MS)
                        row = pick(ui.value)
                    }
                    row
                }
            } finally {
                collector.cancel()
            }
        }

    private suspend fun SearchViewModel.awaitSearchRow(pick: (SearchUi) -> SearchResultRow?): SearchResultRow =
        withContext(Dispatchers.Default) {
            val collector = launch { ui.collect { } }
            try {
                withTimeout(AWAIT_TIMEOUT_MS) {
                    var row = pick(ui.value)
                    while (row == null) {
                        delay(POLL_MS)
                        row = pick(ui.value)
                    }
                    row
                }
            } finally {
                collector.cancel()
            }
        }

    private companion object {
        const val ME = "me"
        const val CID = "conv1"
        const val OTHER_CID = "conv2"
        const val MSG = "srv-1"
        const val OTHER = "srv-2"
        const val GONE = "srv-3"
        const val PENDING = "client-pending"
        const val UNHELD = "srv-900"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L

        /** `GET /starred` with nothing in it — search's own body shape, which is the point. */
        const val EMPTY_STARRED = """{"results":[],"next_cursor":null,"has_more":false}"""

        /**
         * Two entries: one for a message this device holds (so the reconcile marks it) and one
         * for a message it does not (so the list still offers it and the jump names it by
         * server id).
         */
        const val REMOTE_STARRED = """
            {
              "results": [
                {"cid":"conv1","message":{"id":"srv-2","sender_id":"peer","seq":2,"rev":2,
                 "type":"text","body":"second message","created_at":"2026-08-09T10:00:02.000Z"}},
                {"cid":"conv2","message":{"id":"srv-900","sender_id":"peer","seq":900,"rev":900,
                 "type":"text","body":"not here yet","created_at":"2026-08-09T11:00:00.000Z"}}
              ],
              "next_cursor": "srv-900",
              "has_more": false
            }
        """
    }
}
