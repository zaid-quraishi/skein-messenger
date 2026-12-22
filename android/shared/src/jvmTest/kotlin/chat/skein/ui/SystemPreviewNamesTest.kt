package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.db.ChatList
import chat.skein.net.SocketEvent
import chat.skein.net.WireMessage
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respond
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SystemPreviewNamesTest {

    private val screens = TestScreens()

    /** What the scripted server answers `/sync` with. */
    private var syncBody = """{"v":1,"t":"sync.request","d":{"batches":[]}}"""

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a system preview names people as the transcript does`() {
        val names = mapOf(CHETAN to "Chetan", ME to "Meera")
        assertEquals("Chetan made Meera an admin", previewText(promoted(), names::get))
        assertEquals(
            systemEventText(promoted(), names::get),
            previewText(promoted(), names::get),
            "one wording in the list and the transcript",
        )
    }

    @Test
    fun `the chat list names the actor and target of a live and a synced system line`() = runTest {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))

        c.applier.apply(SocketEvent.MsgNew(GID, system(1, promoted())))
        assertEquals("Chetan made Meera an admin", awaitPreview(vm) { it?.contains("admin") == true })

        // My own rename, from another device, arriving by the sync batch (the e42 case).
        syncBody = """
            {"v":1,"t":"sync.request","d":{"batches":[{"cid":"$GID","last_rev":2,"last_seq":2,"has_more":false,
              "messages":[{"id":"srv-2","sender_id":null,"seq":2,"rev":2,"type":"system",
                           "body":"{\"k\":\"title_changed\",\"a\":$ME,\"v\":\"Work Renamed Web\"}",
                           "created_at":"2026-09-23T10:00:02.000Z"}]}]}}
        """.trimIndent()
        c.syncEngine.syncConversation(GID)
        assertEquals("Meera changed the name to \"Work Renamed Web\"", awaitPreview(vm) { it?.contains("Renamed") == true })
    }

    /**
     * Live-proof re-check (x02-own-rename-live): the rename arrives live and is named, then
     * the `conv.changed` delta lands carrying the server's preview, which for a system line is
     * a generic marker with no names. The row must still name the actor: it is worded from the
     * newest message's own body, as the web words it, never from the generic text.
     */
    @Test
    fun `a delta's generic preview does not unname a live rename`() = runTest {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))

        c.applier.apply(SocketEvent.MsgNew(GID, system(1, """{"k":"title_changed","a":$CHETAN,"v":"Work By Chetan"}""")))
        assertEquals("Chetan changed the name to \"Work By Chetan\"", awaitPreview(vm) { it?.contains("Work By Chetan") == true })

        c.conversations.applyDelta(ME, emptyList(), listOf(renamedByDelta()), emptyList(), null)
        val afterDelta = awaitRow(vm) { it.last_message_preview == GENERIC }
        assertEquals(GENERIC, afterDelta?.first?.last_message_preview, "seed: the list holds the delta's generic preview")
        assertEquals("Chetan changed the name to \"Work By Chetan\"", afterDelta?.second)

        // A text sent after it is the newest message again, and the row says that instead.
        val text = system(2, "new name, who dis").copy(senderId = CHETAN, type = "text")
        c.applier.apply(SocketEvent.MsgNew(GID, text))
        assertEquals("new name, who dis", awaitPreview(vm) { it == "new name, who dis" })
    }

    private fun renamedByDelta() = chat.skein.net.WireConversation(
        id = GID,
        type = "group",
        title = "Work By Chetan",
        lastSeq = 1,
        lastRev = 1,
        lastMessageAt = "2026-09-23T10:00:01.000Z",
        lastMessagePreview = GENERIC,
        lastMessageSenderId = null,
        participants = listOf(chat.skein.net.WireParticipant(userId = ME, lastReadSeq = 1)),
    )

    private fun promoted() = """{"k":"member_promoted","a":$CHETAN,"t":[$ME]}"""

    private suspend fun signedIn(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            val answer = if (request.url.encodedPath.endsWith("/sync")) syncBody else "{}"
            respond(answer, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.transaction {
            c.db.conversationQueries.upsertConversation(
                id = GID, type = "group", title = "Work", avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = 1_000, preview = null, senderId = null, memberCount = 2,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = 1, membersCanEditInfo = 1, request = 0, pending = 0,
            )
            c.db.participantQueries.upsertRosterMember(GID, ME, "admin", 1)
            c.db.participantQueries.upsertRosterMember(GID, CHETAN, "admin", 1)
            c.db.userQueries.upsertUser(ME, "p30lmeera", "Meera", null, null, 0)
            c.db.userQueries.upsertUser(CHETAN, "p30lchetan", "Chetan", null, null, 0)
        }
        return c
    }

    /** The row's preview as the chat list renders it, once [ready] says it has arrived. */
    private suspend fun awaitPreview(vm: ChatListViewModel, ready: (String?) -> Boolean): String? = withContext(Dispatchers.Default) {
        val collector = launch { vm.ui.collect { } }
        try {
            fun rendered(): String? {
                val ui = vm.ui.value
                return ui.rows.firstOrNull { it.id == GID }?.let(ui::preview)
            }
            withTimeoutOrNull(AWAIT_MS) { while (!ready(rendered()) || rendered()?.contains("omeone") == true) delay(POLL_MS) }
            rendered()
        } finally {
            collector.cancel()
        }
    }

    /** The row and its rendered preview, once the list's row satisfies [ready]. */
    private suspend fun awaitRow(vm: ChatListViewModel, ready: (ChatList) -> Boolean): Pair<ChatList, String?>? =
        withContext(Dispatchers.Default) {
            val collector = launch { vm.ui.collect { } }
            try {
                withTimeoutOrNull(AWAIT_MS) {
                    while (vm.ui.value.rows.firstOrNull { it.id == GID }?.let(ready) != true) delay(POLL_MS)
                }
                val ui = vm.ui.value
                ui.rows.firstOrNull { it.id == GID }?.let { it to ui.preview(it) }
            } finally {
                collector.cancel()
            }
        }

    private fun system(seq: Long, body: String) = WireMessage(
        id = "srv-$seq",
        senderId = null,
        seq = seq,
        rev = seq,
        type = "system",
        body = body,
        createdAt = "2026-09-23T10:00:0$seq.000Z",
    )

    private companion object {
        const val ME = "750"
        const val CHETAN = "7"
        const val GID = "1190"

        /** The server's `Preview::MARKER` + kind: what a delta says about a system line. */
        val GENERIC = Char(1) + "title_changed"
        const val AWAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
