package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.net.WireConversation
import chat.skein.net.WireMessage
import chat.skein.net.WireParticipant
import chat.skein.platform.RecordingNotifier
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClearIfReadTest {

    private val booted = mutableListOf<AppContainer>()
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""
    private var deltaBody = """{"conversations":[],"users":[],"removed":[],"badge":0}"""

    @AfterTest
    fun tearDown() = booted.forEach { it.appScope.cancel() }

    private suspend fun seeded(): Pair<AppContainer, RecordingNotifier> {
        val platform = TestPlatform()
        platform.handler = { request ->
            val path = request.url.encodedPath
            val body = when {
                path.endsWith("/sync") -> syncBody
                path.endsWith("/conversations") && request.method == HttpMethod.Get -> deltaBody
                else -> "{}"
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform).also { booted += it }
        val notifier = RecordingNotifier().also { c.notifier = it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.conversations.applyDelta(ME, emptyList(), listOf(conversation(myRead = 0)), emptyList(), null)
        c.messages.applyServerMessages(CID, (1L..3L).map { wire(it, PEER) })
        notifier.cleared.clear()
        return c to notifier
    }

    private fun conversation(myRead: Long) = WireConversation(
        id = CID,
        type = "dm",
        lastSeq = 3,
        lastRev = 3,
        participants = listOf(WireParticipant(userId = ME, lastReadSeq = myRead), WireParticipant(userId = PEER, lastReadSeq = 3)),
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

    @Test
    fun `a self read past the newest line from others clears the notification`() = runTest {
        val (c, notifier) = seeded()

        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 3, null))

        assertEquals(listOf(CID), notifier.cleared.toList())
    }

    @Test
    fun `a self read below the newest line from others clears nothing`() = runTest {
        val (c, notifier) = seeded()

        c.applier.apply(SocketEvent.ReadUpdate(CID, ME, 2, null))

        assertTrue(notifier.cleared.isEmpty(), "message 3 is still unread: ${notifier.cleared}")
    }

    @Test
    fun `my own live message from another device clears it`() = runTest {
        val (c, notifier) = seeded()

        c.applier.apply(SocketEvent.MsgNew(CID, wire(4, ME)))

        assertEquals(listOf(CID), notifier.cleared.toList(), "a reply from the browser is a read")
    }

    @Test
    fun `my own message in a sync batch clears it`() = runTest {
        val (c, notifier) = seeded()
        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":4,"last_seq":4,"has_more":false,
              "messages":[{"id":"srv-4","sender_id":"$ME","seq":4,"rev":4,"type":"text","body":"from the web",
                           "created_at":"2026-09-23T10:00:04.000Z"}]}]}}
        """.trimIndent()

        c.syncEngine.syncConversation(CID)

        assertEquals(listOf(CID), notifier.cleared.toList())
    }

    @Test
    fun `my own row in a delta page clears it`() = runTest {
        val (c, notifier) = seeded()
        deltaBody = """
            {"conversations":[{"id":"$CID","type":"dm","last_seq":3,"last_rev":3,
               "participants":[{"user_id":"$ME","last_read_seq":3},{"user_id":"$PEER","last_read_seq":3}]}],
             "users":[],"removed":[],"badge":0}
        """.trimIndent()

        c.syncEngine.refreshConversations()

        assertEquals(listOf(CID), notifier.cleared.toList())
    }

    @Test
    fun `a delta page of ten read chats makes one batched clear, not ten`() = runTest {
        val (c, notifier) = seeded()
        val page = (1..10).joinToString(",") { n ->
            """{"id":"r$n","type":"dm","last_seq":1,"last_rev":1,
                "participants":[{"user_id":"$ME","last_read_seq":1},{"user_id":"$PEER","last_read_seq":1}]}"""
        }
        deltaBody = """{"conversations":[$page],"users":[],"removed":[],"badge":0}"""
        notifier.clearCalls.clear()

        c.syncEngine.refreshConversations()

        assertEquals(1, notifier.clearCalls.size, "one batched clear per page: ${notifier.clearCalls}")
        assertEquals((1..10).map { "r$it" }.toSet(), notifier.clearCalls.single().toSet())
    }

    @Test
    fun `clearIfRead leaves a chat with something unread alone`() = runTest {
        val (c, notifier) = seeded()

        c.syncEngine.clearIfRead(CID)

        assertTrue(notifier.cleared.isEmpty())
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "d1"
    }
}
