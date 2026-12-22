package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.StarRepository
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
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
import kotlin.test.assertTrue

class SearchStarredTombstoneTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun signedIn(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/starred")) {
                respond(EMPTY_STARRED, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write { c.db.userQueries.upsertUser(GHOST, "", "", null, null, 1L) }
        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = MSG,
                    senderId = GHOST,
                    seq = 1L,
                    rev = 1L,
                    type = "text",
                    body = "hello from someone who is gone",
                    createdAt = "2026-08-09T10:00:01.000Z",
                ),
            ),
        )
        return c
    }

    private fun AppContainer.quiet(platform: TestPlatform): StarRepository =
        StarRepository(db, write, api, platform.clock, platform.outboxScheduler) { }

    @Test
    fun `a search hit from a deleted sender carries the tombstone flag, not the raw stored name`() = runTest {
        val c = signedIn()

        val vm = screens.open(SearchViewModel(c))
        vm.onQueryChange("hello")
        val row = vm.awaitSearchRow { it.messages.firstOrNull { r -> r.serverId == MSG } }

        assertTrue(row.senderDeleted, "a deleted sender's search result must carry the tombstone flag: $row")
    }

    @Test
    fun `a starred entry from a deleted sender carries the tombstone flag, not the raw stored name`() = runTest {
        val c = signedIn()
        val platform = TestPlatform().also {
            it.handler =
                { respond(EMPTY_STARRED, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())) }
        }
        c.quiet(platform).star(MSG, starred = true)

        val vm = screens.open(StarredViewModel(c))
        val row = vm.awaitRow { it.rows.firstOrNull { r -> r.serverId == MSG } }

        assertTrue(row.senderDeleted, "a deleted sender's starred entry must carry the tombstone flag: $row")
    }

    /**
     * The falsifying control: an ordinary, live sender must NOT be flagged deleted — a search
     * or starred row over-marking every sender would pass the two tests above for the wrong
     * reason.
     */
    @Test
    fun `a search hit from a live sender is not flagged deleted`() = runTest {
        val c = signedIn()
        c.write.write { c.db.userQueries.upsertUser(LIVE, "asha", "Asha", null, null, 0L) }
        c.messages.applyServerMessages(
            CID,
            listOf(
                WireMessage(
                    id = "srv-live",
                    senderId = LIVE,
                    seq = 2L,
                    rev = 2L,
                    type = "text",
                    body = "hello from someone who is still here",
                    createdAt = "2026-08-09T10:00:02.000Z",
                ),
            ),
        )

        val vm = screens.open(SearchViewModel(c))
        vm.onQueryChange("hello")
        val row = vm.awaitSearchRow { it.messages.firstOrNull { r -> r.serverId == "srv-live" } }

        assertTrue(!row.senderDeleted, "a live sender must not be flagged deleted: $row")
    }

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
        const val MSG = "srv-1"
        const val GHOST = "ghost"
        const val LIVE = "live-asha"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
        const val EMPTY_STARRED = """{"results":[],"next_cursor":null,"has_more":false}"""
    }
}
