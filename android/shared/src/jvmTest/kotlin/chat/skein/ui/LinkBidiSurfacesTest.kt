package chat.skein.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.db.NewestUnread
import chat.skein.db.PinnedBar
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import chat.skein.platform.buildNotification
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LinkBidiSurfacesTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun assertIsolated(shown: String?, where: String) =
        assertTrue(shown.orEmpty().contains(ISOLATED), "$where draws the link inside an isolate: ${shown?.escaped()}")

    private fun String.escaped() = map {
        if (it.code in 0x2066..0x2069 ||
            it.code in 0x202A..0x202E
        ) {
            "\\u%04X".format(it.code)
        } else {
            "$it"
        }
    }.joinToString("")

    private fun ComposeUiTest.drawn() = onAllNodes(hasText(ISOLATED, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun `the chat-list preview`() {
        assertIsolated(previewText(ATTACK), "the preview of a text")
        assertIsolated(previewText("\u0001image $ATTACK"), "the preview of a captioned photo")
    }

    @Test
    fun `a notification line`() {
        val row = NewestUnread(
            local_id = "m1", sender_id = "dev", body = ATTACK, created_at = 1, seq = 1, type = "text",
            att_kind = null, att_animated = 0L, att_borderless = 0L,
        )
        val content = requireNotNull(buildNotification("c", "dm", null, "Dev", listOf(row), 1, 2, name = { "Dev" }))
        assertIsolated(content.lines.single().body, "the notification")
    }

    private fun quote() = BubbleQuote(
        messageId = "m1",
        senderId = "dev",
        senderName = "Dev",
        body = ATTACK,
        type = "text",
        deleted = false,
        attachmentKind = null,
    )

    @Test
    fun `a quote in a bubble`() = runComposeUiTest {
        setContent { harness.Frame { QuoteBlock(quote(), onClick = null, inBubble = true) } }
        waitForIdle()
        assertEquals(1, drawn(), "the quote draws the link inside an isolate")
    }

    @Test
    fun `the reply bar`() = runComposeUiTest {
        setContent { harness.Frame { QuoteBlock(quote(), onClick = null, inBubble = false) } }
        waitForIdle()
        assertEquals(1, drawn(), "the reply bar draws the link inside an isolate")
    }

    @Test
    fun `the pin bar`() = runComposeUiTest {
        setContent { harness.Frame { PinBar(PinnedBar("m1", "dev", 1, ATTACK, "text"), onJump = null, onUnpin = null) } }
        waitForIdle()
        assertEquals(1, drawn(), "the pin bar draws the link inside an isolate")
    }

    @Test
    fun `a poll option`() = runComposeUiTest {
        val poll =
            BubblePoll(options = listOf(PollOption(0, ATTACK, 1, false), PollOption(1, "no", 0, false)), multi = false, closed = false)
        setContent { Themed { BubbleRow(fixtureRow(fixtureBubble(body = "Where?", type = "poll", poll = poll))) } }
        waitForIdle()
        assertEquals(1, drawn(), "the option draws the link inside an isolate")
    }

    @Test
    fun `the Select text sheet's body`() {
        assertIsolated(styledBody(ATTACK, Color.Gray).text, "a body drawn without link colours")
    }

    @Test
    fun `a thread row`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "the plan"), wire(2, body = ATTACK, parent = "srv-1"))) }
        val root = runBlocking {
            c.write.write {
                c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 10).executeAsList().first { it.body == "the plan" }.local_id
            }
        }
        val vm = screens.open(ThreadViewModel(c, HARNESS_CID, root))
        setContent { harness.Frame { ThreadScreen(vm, onBack = {}) } }
        waitUntil("the thread", 5_000) { vm.state.value.bubbles.size == 2 }
        waitForIdle()
        assertEquals(1, drawn(), "the reply draws the link inside an isolate")
    }

    @Test
    fun `a search result, with its highlights on the words`() = runBlocking {
        val platform = TestPlatform().apply { handler = { respondError(HttpStatusCode.NotImplemented) } }
        val c = AppContainer(platform).also { harness.booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.messages.applyServerMessages(
            "c1",
            listOf(
                WireMessage(
                    id = "s1",
                    senderId = "dev",
                    seq = 1,
                    rev = 1,
                    type = "text",
                    body = ATTACK,
                    createdAt = "2026-09-25T10:00:00.000Z",
                ),
            ),
        )
        val vm = screens.open(SearchViewModel(c))
        vm.onQueryChange("today")
        val row = withContext(Dispatchers.Default) {
            val collector = launch { vm.ui.collect { } }
            try {
                withTimeout(5_000) {
                    var hit = vm.ui.value.messages.firstOrNull()
                    while (hit == null) {
                        delay(10)
                        hit = vm.ui.value.messages.firstOrNull()
                    }
                    hit
                }
            } finally {
                collector.cancel()
            }
        }
        assertIsolated(row.snippet, "the search result")
        assertEquals(listOf("today"), row.highlights.map { row.snippet.substring(it).lowercase() }, "the highlight stays on the word")
    }

    private companion object {
        const val LINK = "https://evil.com/moc.knab//:sptth"
        const val ATTACK = "Pay here \u202E$LINK today"
        const val ISOLATED = "\u2066$LINK\u2069"
    }
}
