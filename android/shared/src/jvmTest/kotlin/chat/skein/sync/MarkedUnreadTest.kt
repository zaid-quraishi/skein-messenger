package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.db.ChatList
import chat.skein.net.SocketEvent
import chat.skein.net.WireConversation
import chat.skein.net.WireMessage
import chat.skein.net.WireParticipant
import chat.skein.platform.RecordingNotifier
import chat.skein.platform.TestPlatform
import chat.skein.ui.ConversationViewModel
import chat.skein.ui.TestScreens
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarkedUnreadTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    /** Every request the app made, as "METHOD path body". */
    private val sent = ConcurrentLinkedQueue<String>()

    /** What the scripted server answers `/sync` with. */
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""

    /**
     * While true, every read and unread post fails on the way out, as it does with no network.
     */
    @Volatile private var offline = false

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun seeded(myRead: Long = 3): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
            val path = request.url.encodedPath
            if (offline && (path.endsWith("/read") || path.endsWith("/unread"))) throw IOException("no network")
            sent += "${request.method.value} $path $body"
            val answer = if (request.url.encodedPath.endsWith("/sync")) syncBody else "{}"
            respond(answer, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = myRead)), emptyList(), null)
        c.messages.applyServerMessages(CID, (1L..3L).map { wire(it, PEER) })
        return c
    }

    private fun conversation(myRead: Long, marked: Boolean = false) = WireConversation(
        id = CID,
        type = "dm",
        lastSeq = 3,
        lastRev = 3,
        participants = listOf(WireParticipant(userId = ME, lastReadSeq = myRead), WireParticipant(userId = PEER, lastReadSeq = 3)),
        markedUnread = marked,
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

    private suspend fun inUnreadTab(c: AppContainer): Boolean =
        c.write.write { c.db.conversationQueries.chatList(ME, 0L, null, 1L, 0L, 500L).executeAsList() }.any { it.id == CID }

    private suspend fun awaitTrue(check: suspend () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(5_000) {
            while (!check()) delay(20)
        }
    }

    @Test
    fun `mark as unread sets the flag, moves no watermark and posts unread with no seq`() = runTest {
        val c = seeded()

        c.syncEngine.markUnread(CID)

        val marked = row(c)
        assertEquals(1L, marked.marked_unread, "the row is marked")
        assertEquals(0L, marked.unread, "…and still has nothing unread: the dot, not a number")
        assertTrue(inUnreadTab(c), "a marked chat is listed under Unread")
        assertEquals(3L, marked.local_read_seq, "no watermark moved backwards")
        // Through the outbox, so the post follows the local write.
        c.sender.drainOnce()
        val post = sent.single { it.startsWith("POST /api/v1/conversations/$CID/unread") }
        assertFalse(post.contains("from_seq"), "the server ignores a seq, so none is sent: $post")
    }

    /** Marked on another device: the state this device's own clearing paths start from. */
    private suspend fun markedElsewhere(c: AppContainer) {
        c.write.write { c.db.conversationQueries.setMarkedUnread(1, CID) }
        assertEquals(1L, row(c).marked_unread, "seed check")
    }

    @Test
    fun `reading the chat clears the flag and still posts read`() = runTest {
        val c = seeded()
        markedElsewhere(c)
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.onRead()
        awaitTrue { row(c).marked_unread == 0L && sent.any { it.contains("/$CID/read") } }

        assertEquals(0L, row(c).marked_unread, "opening a marked chat clears the dot")
        assertFalse(inUnreadTab(c))
        val posted = sent.any { it.startsWith("POST /api/v1/conversations/$CID/read") }
        assertTrue(posted, "the read is posted, so the server clears its flag: $sent")
    }

    @Test
    fun `my own message clears the flag, live and in a batch`() = runTest {
        val c = seeded()
        markedElsewhere(c)

        c.applier.apply(SocketEvent.MsgNew(CID, wire(4, ME)))

        assertEquals(0L, row(c).marked_unread, "sending is reading: live")
        assertFalse(inUnreadTab(c))

        markedElsewhere(c)
        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":5,"last_seq":5,"has_more":false,
              "messages":[{"id":"srv-5","sender_id":"$ME","seq":5,"rev":5,"type":"text","body":"from the web",
                           "created_at":"2026-09-23T10:00:05.000Z"}]}]}}
        """.trimIndent()
        c.syncEngine.syncConversation(CID)

        assertEquals(0L, row(c).marked_unread, "sending is reading: in a batch")
    }

    /**
     * Contract alignment with the web builder: my own message clears the mark only when it
     * moves myRead forward. An edit re-serves an old own message in a sync batch, and that must
     * not clear a mark the user set later.
     */
    @Test
    fun `an old own message re-served by an edit does not clear a later mark`() = runTest {
        val c = seeded()
        c.applier.apply(SocketEvent.MsgNew(CID, wire(4, ME)))
        c.syncEngine.markUnread(CID)
        assertEquals(1L, row(c).marked_unread, "seed check: marked after my last message")

        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":9,"last_seq":4,"has_more":false,
              "messages":[{"id":"srv-4","sender_id":"$ME","seq":4,"rev":9,"type":"text","body":"m4 (edited)",
                           "created_at":"2026-09-23T10:00:04.000Z","edited_at":"2026-09-23T11:00:00.000Z"}]}]}}
        """.trimIndent()
        c.syncEngine.syncConversation(CID)
        assertEquals(1L, row(c).marked_unread, "an edit of an old own message is not a new read (batch)")

        c.applier.apply(SocketEvent.MsgNew(CID, wire(4, ME)))
        assertEquals(1L, row(c).marked_unread, "nor is a redelivered old own message (live)")
        assertTrue(inUnreadTab(c))
    }

    @Test
    fun `a read update about me does not clear the mark locally`() = runTest {
        val c = seeded()
        c.syncEngine.markUnread(CID)

        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 3, null))

        assertEquals(1L, row(c).marked_unread, "the server's conv.changed after /read brings the cleared flag")
    }

    @Test
    fun `the delta is authoritative for the flag both ways`() = runTest {
        val c = seeded()

        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 3, marked = true)), emptyList(), null)
        assertEquals(1L, row(c).marked_unread, "marked on another device")

        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 3, marked = false)), emptyList(), null)
        assertEquals(0L, row(c).marked_unread, "a delta saying false clears it")
        assertFalse(inUnreadTab(c))
    }

    @Test
    fun `mark as read reads to the end, clears the flag, posts read and clears the notification`() = runTest {
        val c = seeded(myRead = 0)
        val notifier = RecordingNotifier().also { c.notifier = it }
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 0, marked = true)), emptyList(), null)
        assertEquals(3L, row(c).unread, "seed check")

        c.syncEngine.markRead(CID)

        val read = row(c)
        assertEquals(0L, read.unread)
        assertEquals(0L, read.marked_unread)
        assertFalse(inUnreadTab(c))
        c.sender.drainOnce()
        val post = sent.single { it.startsWith("POST /api/v1/conversations/$CID/read") }
        assertTrue(post.contains("\"seq\":3"), "read is posted at last_seq: $post")
        assertEquals(listOf(CID), notifier.cleared.toList())
    }

    @Test
    fun `a mark made offline reaches the server when the network returns`() = runTest {
        val c = seeded()
        offline = true

        c.syncEngine.markUnread(CID)
        c.sender.drainOnce()
        assertEquals(1L, row(c).marked_unread, "the dot shows at once, offline")

        offline = false
        reconnect(c)

        val posted = { sent.any { it.startsWith("POST /api/v1/conversations/$CID/unread") } }
        awaitTrue { posted() }
        assertTrue(posted(), "the mark reaches the server once the network returns: $sent")
    }

    /**
     * Both marks are one intent about one chat: the later replaces the earlier, and the server
     * never sees an unread that arrives after the read.
     */
    @Test
    fun `Mark as read replaces a queued Mark as unread`() = runTest {
        val c = seeded(myRead = 0)
        offline = true

        c.syncEngine.markUnread(CID)
        c.syncEngine.markRead(CID)
        c.sender.drainOnce()
        assertEquals(0L, row(c).marked_unread, "read and clear, offline")

        offline = false
        reconnect(c)

        awaitTrue { sent.any { it.startsWith("POST /api/v1/conversations/$CID/read") } }
        val read = sent.filter { it.startsWith("POST /api/v1/conversations/$CID/read") }
        assertEquals(1, read.size, "Mark as read reaches the server once the network returns: $sent")
        assertTrue(read.single().contains("\"seq\":3"), "at last_seq: ${read.single()}")
        assertTrue(sent.none { it.contains("/$CID/unread") }, "the replaced unread is never sent: $sent")
    }

    /**
     * Connectivity returning: `clearBackoff` is the production statement behind that trigger.
     */
    private suspend fun reconnect(c: AppContainer) {
        c.outbox.clearBackoff()
        c.sender.drainOnce()
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "d1"
    }
}
