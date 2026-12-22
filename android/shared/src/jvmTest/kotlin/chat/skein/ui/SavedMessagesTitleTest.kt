package chat.skein.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.data.StarRepository
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Saved Messages is named, not numbered.
 *
 * Every account holds one self conversation: a dm whose only live member is its owner. The
 * server gives it no title and there is no peer to take a name from, so the chat list fell back
 * to the conversation id and showed "966".
 */
@OptIn(ExperimentalTestApi::class)
class SavedMessagesTitleTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * Signed in as [ME], holding the self conversation [SAVED], a dm with Asha, and a stub.
     */
    private fun signedIn(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            when {
                request.method == HttpMethod.Get && path.endsWith("/conversations") -> respond(DELTA, HttpStatusCode.OK, json)
                path.endsWith("/starred") -> respond(EMPTY_STARRED, HttpStatusCode.OK, json)
                else -> respondError(HttpStatusCode.NotImplemented)
            }
        }
        val c = AppContainer(platform).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = ME, deviceId = "d1")
            c.syncEngine.refreshConversations()
            // A `msg.new` stub: no members yet, one round trip wide. It must not read as Saved
            // Messages — only a dm the server says has exactly one member is.
            c.write.write { c.db.conversationQueries.insertStubIfAbsent(STUB, "dm") }
        }
        return c
    }

    @Test
    fun `the chat list names the self conversation Saved messages, not its id`() = runComposeUiTest {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))

        setContent { ChatListScreen(vm, onOpenConversation = {}, onOpenSettings = {}) }
        waitUntil(timeoutMillis = WAIT_MS) { onAllNodesWithText("Asha", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

        onNodeWithText(
            SAVED_MESSAGES,
            useUnmergedTree = true,
        ).assertExists("the self conversation must be named, as the web client names it")
        onAllNodesWithText(SAVED, useUnmergedTree = true).assertCountEquals(0)
        // Exactly one: neither the dm with Asha nor the stub may be taken for it.
        onAllNodesWithText(SAVED_MESSAGES, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun `the conversation header names the self conversation Saved messages`() = runComposeUiTest {
        val c = signedIn()
        val vm = screens.open(ConversationViewModel(c, SAVED))

        // The top bar alone: the whole screen cannot compose on the desktop JVM, because the
        // composer's `Modifier.contentReceiver` is not implemented on skiko.
        setContent {
            val state by vm.state.collectAsState()
            ConversationTopBar(vm, state, onBack = {}, onOpenMembers = {})
        }
        waitUntil(timeoutMillis = WAIT_MS) { !vm.state.value.loading }
        waitForIdle()

        onNodeWithText(SAVED_MESSAGES, useUnmergedTree = true).assertExists("the header the row opens must name it too")
    }

    @Test
    fun `a starred message in the self conversation is labelled Saved messages, not its id`() = runComposeUiTest {
        val c = signedIn()
        runBlocking {
            c.messages.applyServerMessages(
                SAVED,
                listOf(
                    WireMessage(
                        id = MSG,
                        senderId = ME,
                        seq = 1L,
                        rev = 1L,
                        type = "text",
                        body = "a note to self",
                        createdAt = "2026-09-22T10:00:00.000Z",
                    ),
                ),
            )
            val quiet = TestPlatform().also { it.handler = { respond(EMPTY_STARRED, HttpStatusCode.OK, json) } }
            StarRepository(c.db, c.write, c.api, quiet.clock, quiet.outboxScheduler) { }.star(MSG, starred = true)
        }
        val vm = screens.open(StarredViewModel(c))

        setContent { StarredScreen(vm, onBack = {}, onJump = {}) }
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodesWithText("a note to self", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        onNodeWithText(SAVED_MESSAGES, useUnmergedTree = true).assertExists("the card names the chat the message is in")
        onAllNodesWithText(SAVED, useUnmergedTree = true).assertCountEquals(0)
    }

    private companion object {
        const val ME = "me"
        const val SAVED = "966"
        const val STUB = "968"
        const val MSG = "srv-966-1"
        const val SAVED_MESSAGES = "Saved messages"
        const val WAIT_MS = 10_000L
        const val EMPTY_STARRED = """{"results":[],"next_cursor":null,"has_more":false}"""

        /**
         * The self conversation as the server serves it: a dm, no title, one member — its
         * owner.
         */
        const val DELTA = """{"conversations":[
            {"id":"966","type":"dm","last_seq":0,"last_rev":1,"member_count":1,"participants":[{"user_id":"me"}]},
            {"id":"967","type":"dm","last_seq":0,"last_rev":1,"member_count":2,"participants":[{"user_id":"me"},{"user_id":"asha"}]}],
          "users":[{"id":"asha","username":"asha","display_name":"Asha"}],"removed":[],"badge":0}"""
    }
}
