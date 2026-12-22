package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.db.ChatList
import chat.skein.net.SocketEvent
import chat.skein.net.WireConversation
import chat.skein.net.WireMessage
import chat.skein.net.WireParticipant
import chat.skein.platform.TestPlatform
import chat.skein.ui.ConversationViewModel
import chat.skein.ui.TestScreens
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadWatermarkTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    /** What the scripted server answers `/sync` with; the one batch case sets it. */
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * A group with three messages from a peer and my own participant row at 0 — the shape
     * every device holds after its first delta.
     */
    private suspend fun seeded(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val body = if (request.url.encodedPath.endsWith("/sync")) syncBody else "{}"
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.conversations.applyDelta(
            me = ME,
            users = emptyList(),
            conversations = listOf(conversation(myRead = 0)),
            removed = emptyList(),
            nextSince = null,
        )
        c.messages.applyServerMessages(CID, (1L..3L).map { wire(it, PEER) })
        return c
    }

    private fun conversation(myRead: Long, lastSeq: Long = 3) = WireConversation(
        id = CID,
        type = "group",
        title = "G",
        lastSeq = lastSeq,
        lastRev = lastSeq,
        participants = listOf(WireParticipant(userId = ME, lastReadSeq = myRead)),
    )

    private fun wire(seq: Long, sender: String) = WireMessage(
        id = "srv-$seq",
        senderId = sender,
        seq = seq,
        rev = seq,
        type = "text",
        body = "m$seq",
        createdAt = "2026-09-23T10:00:0$seq.000Z",
    )

    private suspend fun row(c: AppContainer): ChatList =
        c.write.write { c.db.conversationQueries.chatList(ME, 0L, null, 0L, 0L, 500L).executeAsList() }.single { it.id == CID }

    private suspend fun unreadTab(c: AppContainer): List<String> =
        c.write.write { c.db.conversationQueries.chatList(ME, 0L, null, 1L, 0L, 500L).executeAsList() }.map { it.id }

    private suspend fun myRead(c: AppContainer): Long = c.write.write { c.db.conversationQueries.byId(CID).executeAsOne().local_read_seq }

    /** The unread number the chat row draws. */
    private fun ChatList.unreadShown(): Long = unread

    private suspend fun assertRead(c: AppContainer, expectedMyRead: Long, case: String) {
        assertEquals(expectedMyRead, myRead(c), "$case: myRead moved forward")
        assertEquals(0L, row(c).unreadShown(), "$case: the chat row shows no unread")
        assertFalse(CID in unreadTab(c), "$case: the Unread tab does not list it")
    }

    /** Polls until [check] holds, for the view model paths that launch their own work. */
    private suspend fun awaitTrue(check: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(5_000) {
            while (!check()) delay(20)
        }
    }

    @Test
    fun `seed check - three unread messages from a peer show as 3 and are listed under Unread`() = runTest {
        val c = seeded()
        assertEquals(3L, row(c).unreadShown())
        assertTrue(CID in unreadTab(c))
    }

    @Test
    fun `(a) reading on this device clears the count although my participant row exists`() = runTest {
        val c = seeded()
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.onRead()
        awaitTrue { myRead(c) == 3L }

        assertRead(c, 3L, "(a) onRead")
    }

    @Test
    fun `(b) a read update about me clears the count`() = runTest {
        val c = seeded()

        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 3, "2026-09-23T10:00:09.000Z"))

        assertRead(c, 3L, "(b) read.update for me")
    }

    @Test
    fun `(c) my own row in a delta moves myRead forward`() = runTest {
        val c = seeded()

        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 3)), emptyList(), null)

        assertRead(c, 3L, "(c) delta self row")
    }

    @Test
    fun `(d) my own live message from another device clears the count`() = runTest {
        val c = seeded()

        c.applier.apply(SocketEvent.MsgNew(CID, wire(4, ME)))

        assertRead(c, 4L, "(d) own msg.new")
    }

    @Test
    fun `(d) my own message in a sync batch clears the count`() = runTest {
        val c = seeded()
        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":4,"last_seq":4,"has_more":false,
              "messages":[{"id":"srv-4","sender_id":"$ME","seq":4,"rev":4,"type":"text","body":"from the web",
                           "created_at":"2026-09-23T10:00:04.000Z"}]}]}}
        """.trimIndent()

        c.syncEngine.syncConversation(CID)

        assertRead(c, 4L, "(d) own message in a batch")
    }

    @Test
    fun `(e) this device's own acknowledged send clears the count`() = runTest {
        val c = seeded()

        c.write.write { c.db.conversationQueries.applyAck(4, 4, 1_000, CID) }

        assertRead(c, 4L, "(e) applyAck")
    }

    @Test
    fun `a read update about a peer moves nothing`() = runTest {
        val c = seeded()

        c.applier.apply(SocketEvent.ReadUpdate(CID, PEER, 3, "2026-09-23T10:00:09.000Z"))

        assertEquals(0L, myRead(c), "a peer's read is not mine")
        assertEquals(3L, row(c).unreadShown())
        assertTrue(CID in unreadTab(c))
    }

    @Test
    fun `myRead never moves backwards`() = runTest {
        val c = seeded()
        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 3, "2026-09-23T10:00:09.000Z"))

        // A reordered, older frame and an older delta row both lose to MAX.
        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 1, "2026-09-23T10:00:01.000Z"))
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 2)), emptyList(), null)

        assertRead(c, 3L, "stale sources")
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "g1"
    }
}
