package chat.skein.data

import chat.skein.db.SkeinDb
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinEndpoints
import chat.skein.net.buildHttpClient
import chat.skein.platform.TestPlatform
import chat.skein.search.SearchQuery
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DecoyEmptyProducersTest {

    private val platform = TestPlatform()
    private val db = SkeinDb(platform.sqlDriver())
    private val write = TransactionRunner(db, Dispatchers.IO)
    private val locked = MutableStateFlow<Set<String>>(emptySet())
    private val decoy = MutableStateFlow(false)

    private val conversations = ConversationRepository(db, write, platform.clock, platform.outboxScheduler, locked, decoy) {}
    private val stars = StarRepository(db, write, api(), platform.clock, platform.outboxScheduler, locked, decoy) {}
    private val search = SearchRepository(db, write, api(), SessionStore(db, write, LocalStore(db, write, platform.media)), locked, decoy)

    private fun api(): SkeinApi =
        SkeinApi(buildHttpClient(platform.httpEngine(), SessionStore(db, write, LocalStore(db, write, platform.media))), SkeinEndpoints())

    private suspend fun seed() = write.transaction {
        db.conversationQueries.insertStubIfAbsent("conv1", "dm")
        db.userQueries.upsertUser("alice", "alice", "Alice", null, null, 0L)
        db.messageQueries.insertPending("m1", "conv1", "alice", null, "ratatouille tonight", 500)
        db.folderQueries.insertFolder("f1", "Work", 0)
        db.starredQueries.star("m1", 500)
    }

    @Test
    fun `chat list, folders and starred are all empty under decoy and return once it clears`() = runTest {
        seed()

        // Real rows, decoy off: the seed is actually there.
        assertEquals(
            listOf("conv1"),
            conversations.chatListFlow("alice").first().map {
                it.id
            },
            "the seed must be visible before decoy proves anything",
        )
        assertEquals(listOf("f1"), conversations.foldersFlow().first().map { it.id }, "seed check")
        assertEquals(1, stars.starredFlow().first().size, "seed check")

        decoy.value = true

        assertEquals(emptyList(), conversations.chatListFlow("alice").first(), "chat list must be empty under decoy")
        assertEquals(emptyList(), conversations.foldersFlow().first(), "the folder tab strip must collapse under decoy")
        assertEquals(emptyList(), stars.starredFlow().first(), "starred must be empty under decoy")
        assertEquals(
            0,
            search.hits(MutableStateFlow(SearchIntent(SearchQuery(terms = listOf("ratatouille"))))).first().size,
            "local search must find nothing under decoy",
        )

        decoy.value = false

        assertEquals(
            listOf("conv1"),
            conversations.chatListFlow("alice").first().map {
                it.id
            },
            "clearing decoy must not have DESTROYED the rows",
        )
        assertEquals(listOf("f1"), conversations.foldersFlow().first().map { it.id })
        assertEquals(1, stars.starredFlow().first().size)
    }

    @Test
    fun `starredFlow is lock-filtered, independent of decoy`() = runTest {
        seed()
        locked.value = setOf("conv1")

        assertTrue(stars.starredFlow().first().isEmpty(), "a starred message in a LOCKED chat must not list")

        locked.value = emptySet()
        assertEquals(1, stars.starredFlow().first().size, "and returns once the chat is unlocked")
    }

    @Test
    fun `archived, request and unread counts are all zeroed under decoy`() = runTest {
        seed()
        write.transaction {
            db.conversationQueries.upsertConversation(
                id = "archived1", type = "dm", title = "archived1", avatarUrl = null, lastSeq = 1, lastRev = 0,
                lastMessageAt = 9_000, preview = "old thread", senderId = "alice", memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = 9_000,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
            )
            db.participantQueries.upsertParticipant(
                cid = "archived1",
                userId = "me",
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
            db.conversationQueries.upsertConversation(
                id = "request1", type = "dm", title = "request1", avatarUrl = null, lastSeq = 1, lastRev = 0,
                lastMessageAt = 9_100, preview = "wants to chat", senderId = "bob", memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 1, pending = 0,
            )
            db.participantQueries.upsertParticipant(
                cid = "request1",
                userId = "me",
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
            db.conversationQueries.upsertConversation(
                id = "conv1", type = "dm", title = "conv1", avatarUrl = null, lastSeq = 1, lastRev = 0,
                lastMessageAt = 500, preview = "ratatouille tonight", senderId = "alice", memberCount = null,
                minReadSeq = 0, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
            )
            db.participantQueries.upsertParticipant(
                cid = "conv1",
                userId = "me",
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
        }

        assertTrue(conversations.archivedSummaryFlow("me").first().any, "seed check: something is actually archived")
        assertTrue(conversations.requestCountFlow("me").first() > 0, "seed check: something is actually a request")
        assertTrue(conversations.unreadChatsFlow("me").first() > 0, "seed check: something is actually unread")

        decoy.value = true

        assertEquals(
            ArchivedSummary(any = false, unreadChats = 0),
            conversations.archivedSummaryFlow("me").first(),
            "the Archived row must be omitted under decoy",
        )
        assertEquals(0L, conversations.requestCountFlow("me").first(), "the Requests row must be omitted (count 0) under decoy")
        assertEquals(0L, conversations.unreadChatsFlow("me").first(), "the Unread chip must read 0 under decoy")
    }

    @Test
    fun `the device list shows this handset alone under decoy and never calls the API`() = runTest {
        val sent = mutableListOf<String>()
        val decoyPlatform = TestPlatform().also {
            it.handler = { request ->
                sent += request.url.encodedPath
                respondError(HttpStatusCode.InternalServerError)
            }
        }
        val decoySession = SessionStore(db, write, LocalStore(db, write, decoyPlatform.media))
        decoySession.save(token = "t", userId = "me", deviceId = "d1")
        val devices = DeviceRepository(
            SkeinApi(buildHttpClient(decoyPlatform.httpEngine(), decoySession), SkeinEndpoints()),
            decoySession,
            isDecoy = { true },
            deviceName = { "jvm" },
        )

        val list = devices.list()

        assertEquals(listOf("d1"), list.map { it.id }, "the handset's own id, and nothing else")
        assertTrue(list.single().current, "SettingsUi.devices treats an absent 'current' row as a bug, never as (0)")
        assertEquals(emptyList(), sent, "GET /devices must never be issued under decoy")
    }

    @Test
    fun `SearchRepository remote (loadMore's own call) is empty under decoy and never reaches the engine`() = runTest {
        val sent = mutableListOf<String>()
        val decoyPlatform = TestPlatform().also {
            it.handler = { request ->
                sent += request.url.encodedPath
                respondError(HttpStatusCode.InternalServerError)
            }
        }
        val decoySession = SessionStore(db, write, LocalStore(db, write, decoyPlatform.media))
        val decoySearch = SearchRepository(
            db,
            write,
            SkeinApi(buildHttpClient(decoyPlatform.httpEngine(), decoySession), SkeinEndpoints()),
            decoySession,
            locked,
            decoy,
            isDecoy = { true },
        )

        val page2 = decoySearch.remote(SearchQuery(terms = listOf("ratatouille")), cursor = "m1")

        assertEquals(emptyList(), page2, "loadMore's own function must return empty under decoy")
        assertEquals(emptyList(), sent, "GET /search must never be issued under decoy")
    }

    private fun serverPage(vararg cids: String) = cids.mapIndexed { i, cid ->
        """{"cid":"$cid","message":{"id":"srv-$cid","sender_id":"peer","seq":${i + 1},"rev":${i + 1},"type":"text",
           "body":"an aubergine gratin","created_at":"2026-08-09T10:00:0${i + 1}.000Z"}}"""
    }.joinToString(",", prefix = """{"results":[""", postfix = """],"next_cursor":null,"has_more":false}""")

    private fun answering(path: String, body: String) {
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith(path)) {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
    }

    @Test
    fun `a later search page drops a locked chat's hits and keeps everyone else's`() = runTest {
        answering("/search", serverPage("conv1", "conv2"))
        locked.value = setOf("conv1")

        val page2 = search.remote(SearchQuery(terms = listOf("aubergine")), cursor = "srv-9")

        assertEquals(listOf("conv2"), page2.map { it.conversationId }, "the locked chat is filtered, the other is not")
    }

    /**
     * GAP #1's server half: `GET /starred` names messages in chats this device may not even
     * hold, so the local mirror's filter alone cannot keep a locked chat off the Starred
     * screen.
     */
    @Test
    fun `the server half of Starred drops a locked chat's entries and keeps everyone else's`() = runTest {
        answering("/starred", serverPage("conv1", "conv2"))
        locked.value = setOf("conv1")

        val server = stars.reconcileStarred()

        assertEquals(listOf("conv2"), server.map { it.conversationId }, "the locked chat is filtered, the other is not")
    }

    @Test
    fun `from and in resolve nothing under decoy, so no picker prints a real name`() = runTest {
        val session = SessionStore(db, write, LocalStore(db, write, platform.media))
        session.save(token = "t", userId = "me", deviceId = "d1")
        val parser = SearchRepository(db, write, api(), session, locked, decoy)
        write.transaction {
            db.userQueries.upsertUser("alice", "alice", "Alice", null, null, 0L)
            db.userQueries.upsertUser("alan", "alan", "Alan", null, null, 0L)
            listOf("g1" to "Aunts", "g2" to "Allotment").forEach { (id, title) ->
                db.conversationQueries.upsertConversation(
                    id = id, type = "group", title = title, avatarUrl = null, lastSeq = 0, lastRev = 0,
                    lastMessageAt = 0, preview = null, senderId = null, memberCount = null,
                    minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                    disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
                )
            }
        }
        assertTrue(parser.parse("from:al").pickers.isNotEmpty(), "seed check: two real contacts match")
        assertTrue(parser.parse("in:a").pickers.isNotEmpty(), "seed check: two real conversation titles match")

        decoy.value = true

        assertEquals(emptyList(), parser.parse("from:al").pickers, "no real contact may be offered as a picker")
        assertEquals(emptyList(), parser.parse("in:a").pickers, "no real conversation title may be offered either")
        assertEquals(null, parser.parse("from:alice").query.fromUserId, "a single match must not resolve either — it degrades to a term")
    }
}
