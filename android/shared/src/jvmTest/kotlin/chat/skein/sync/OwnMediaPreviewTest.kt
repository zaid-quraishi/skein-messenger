package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.net.WireAttachment
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OwnMediaPreviewTest {

    private val booted = mutableListOf<AppContainer>()

    /** What the scripted server answers `/sync` with. */
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun signedIn(preview: String? = null, lastSeq: Long = 0): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val answer = if (request.url.encodedPath.endsWith("/sync")) syncBody else "{}"
            respond(answer, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.transaction {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = lastSeq, lastRev = lastSeq,
                lastMessageAt = 1_000, preview = preview, senderId = ME, memberCount = 2,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = 1, membersCanEditInfo = 1, request = 0, pending = 0,
            )
        }
        return c
    }

    private suspend fun AppContainer.preview(): String? = write.write {
        db.conversationQueries.byId(CID).executeAsOne().last_message_preview
    }

    private fun message(seq: Long, type: String, body: String?, attachment: WireAttachment?, deletedAt: String? = null) = WireMessage(
        id = "srv-$seq",
        senderId = ME,
        seq = seq,
        rev = seq,
        type = type,
        body = body,
        createdAt = "2026-09-25T10:00:0$seq.000Z",
        attachment = attachment,
        deletedAt = deletedAt,
    )

    private fun attachment(kind: String, mime: String, animated: Boolean = false, borderless: Boolean = false) = WireAttachment(
        id = "att-$kind-$mime-$animated-$borderless",
        kind = kind,
        mime = mime,
        size = 1_000,
        animated = animated,
        borderless = borderless,
    )

    @Test
    fun `the echo of my own media writes its marker`() = runTest {
        val cases = listOf(
            message(1, "voice", null, attachment("voice", "audio/ogg")) to "voice",
            message(2, "media", null, attachment("image", "image/gif", animated = true)) to "gif",
            message(3, "media", "dinner", attachment("image", "image/jpeg")) to "image dinner",
            message(4, "media", null, attachment("image", "image/png", borderless = true)) to "sticker",
            message(5, "location", null, null) to "location",
        )
        val c = signedIn()
        for ((m, want) in cases) {
            c.applier.apply(SocketEvent.MsgNew(CID, m))
            assertEquals(MARKER + want, c.preview(), "msg.new of a ${m.type} (${m.attachment?.mime})")
        }
    }

    @Test
    fun `an edited caption keeps its photo's marker`() = runTest {
        val c = signedIn()
        c.applier.apply(SocketEvent.MsgNew(CID, message(1, "media", "dinner", attachment("image", "image/jpeg"))))
        c.applier.apply(SocketEvent.MsgEdit(CID, "srv-1", seq = 1, rev = 2, editedAt = "2026-09-25T10:00:09.000Z", body = "supper"))
        assertEquals(MARKER + "image supper", c.preview(), "as EditMessage.php writes it")
    }

    @Test
    fun `a cold start's sync keeps the marker the server gave`() = runTest {
        val c = signedIn(preview = MARKER + "voice", lastSeq = 1)
        syncBody = """{"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":1,"last_seq":1,"messages":[""" +
            """{"id":"srv-1","sender_id":"$ME","seq":1,"rev":1,"type":"voice","body":null,"created_at":"2026-09-25T10:00:01.000Z",""" +
            """"attachment":{"id":"att-1","kind":"voice","mime":"audio/ogg","size":1000}}]}]}}"""

        c.syncEngine.syncConversation(CID)

        assertEquals(MARKER + "voice", c.preview(), "the relaunch sync leaves the voice note's marker")
    }

    @Test
    fun `a synced tombstone reads as deleted`() = runTest {
        val c = signedIn(lastSeq = 0)
        syncBody = """{"v":1,"t":"sync.request","d":{"batches":[{"cid":"$CID","last_rev":2,"last_seq":1,"messages":[""" +
            """{"id":"srv-1","sender_id":"$ME","seq":1,"rev":2,"type":"text","body":null,"created_at":"2026-09-25T10:00:01.000Z",""" +
            """"deleted_at":"2026-09-25T10:00:05.000Z"}]}]}}"""

        c.syncEngine.syncConversation(CID)

        assertEquals(MARKER + "deleted", c.preview())
    }

    private companion object {
        const val CID = "c1"
        const val ME = "me"
        val MARKER = Char(1).toString()
    }
}
