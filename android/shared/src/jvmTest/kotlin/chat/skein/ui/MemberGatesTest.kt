package chat.skein.ui

import chat.skein.AppContainer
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The member screen's two gates, and the one roster line that had neither. */
class MemberGatesTest {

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

    /**
     * Remove is admin-only AND never the reader's own row, which is the whole predicate.
     *
     * Self-removal is refused before the transaction opens, so the reader's own line offered a
     * request whose only possible answer was `422 use_leave`. Leave, at the foot of the
     * screen, is the way out and is drawn for everybody — including for the admin this hides
     * it from.
     */
    @Test
    fun `an admin's own line offers no Remove, and every other line does`() {
        assertFalse(offersRemove(meAdmin = true, meId = ME, memberId = ME), "self-removal is always 422 use_leave")
        assertTrue(offersRemove(meAdmin = true, meId = ME, memberId = PEER), "removing somebody else is the ordinary case")
        assertFalse(offersRemove(meAdmin = false, meId = ME, memberId = PEER), "a member removes nobody")
        assertFalse(offersRemove(meAdmin = false, meId = ME, memberId = ME), "and least of all themselves")
    }

    @Test
    fun `an edit-info member may edit the identity but administers nothing`() = runTest {
        val container = signedIn(myRole = "member", membersCanEditInfo = 1)
        val ui = screens.open(MemberListViewModel(container, CID)).await { it.rows.size == 2 }

        assertFalse(ui.meAdmin, "the permission does not make anybody an admin")
        assertTrue(ui.meCanEditInfo, "but it does admit them to the title, the avatar and the description")
        assertEquals(ME, ui.meId, "the row gate's input is the signed-in user")
        assertFalse(offersRemove(ui.meAdmin, ui.meId, ME), "no Remove on their own line")
        assertFalse(offersRemove(ui.meAdmin, ui.meId, PEER), "and none on anybody else's either")
    }

    /**
     * An admin passes both gates whatever the permission says — the flag widens the set of
     * people who may edit the identity and never narrows it — and may remove anybody but
     * themselves.
     */
    @Test
    fun `an admin passes both gates with the permission off`() = runTest {
        val container = signedIn(myRole = "admin", membersCanEditInfo = 0)

        /*
         * `meAdmin` IS the LOAD SIGNAL here, NOT A FREE ASSERTION, and the difference is why
         * this line reads oddly.
         *
         * The screen combines two independent sources over the same roster fetch: the
         * participant list, and `myParticipantFlow`, which is its own SQLDelight query mapped
         * on `Dispatchers.IO`. `combine` emits on whichever lands first, so `rows.size == 2` is
         * reachable while `mine` is still null -- and a null `mine` makes `meAdmin` false.
         */
        val ui = screens.open(MemberListViewModel(container, CID))
            .await { it.rows.size == 2 && it.meAdmin }

        assertTrue(ui.meCanEditInfo, "an admin may always edit the identity, permission or no permission")
        assertFalse(offersRemove(ui.meAdmin, ui.meId, ME), "the one line an admin may not remove is their own")
        assertTrue(offersRemove(ui.meAdmin, ui.meId, PEER), "admins are peers — an admin may remove another")
    }

    /**
     * A signed-in container holding one group, with the roster the screen fetches on open
     * scripted to give [myRole] to the reader and the other role to the second member. The
     * conversation row is seeded directly because the roster response does not carry the
     * permission flags — they ride the conversation delta, which is where the screen reads
     * them from.
     */
    private suspend fun signedIn(myRole: String, membersCanEditInfo: Long): AppContainer {
        val platform = TestPlatform()
        platform.handler = { request ->
            if (request.url.encodedPath.endsWith("/participants")) {
                respond(roster(myRole), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
            } else {
                respondError(HttpStatusCode.NotImplemented)
            }
        }
        val container = AppContainer(platform).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }
        container.write.write {
            container.db.conversationQueries.upsertConversation(
                id = CID,
                type = "group",
                title = "Sunday football",
                avatarUrl = null,
                lastSeq = 1,
                lastRev = 1,
                lastMessageAt = 1_000,
                preview = "hello",
                senderId = null,
                memberCount = 2,
                minReadSeq = 0,
                minDeliveredSeq = 0,
                folderId = null,
                archivedAt = null,
                disappearSeconds = null,
                membersCanSend = 1,
                membersCanEditInfo = membersCanEditInfo,
                request = 0,
                pending = 0,
            )
        }
        return container
    }

    private fun roster(myRole: String): String {
        val theirs = if (myRole == "admin") "member" else "admin"
        return """
            {"participants":[{"user_id":"$ME","role":"$myRole","joined_at":"2024-01-01T00:00:00Z"},
                             {"user_id":"$PEER","role":"$theirs","joined_at":"2024-01-01T00:00:00Z"}],
             "users":[{"id":"$ME","username":"me_","display_name":"Me"},
                      {"id":"$PEER","username":"asha","display_name":"Asha"}],
             "description":"Sunday, 6pm"}
        """.trimIndent()
    }

    /**
     * The first state matching [predicate]. A collector is launched because
     * `stateIn(WhileSubscribed)` starts nothing until somebody subscribes, and real
     * dispatchers are used for [CreateGroupViewModelTest]'s recorded reason: half this flow
     * resumes on dispatchers a virtual clock does not govern.
     */
    private suspend fun MemberListViewModel.await(predicate: (MemberListUi) -> Boolean): MemberListUi = withContext(Dispatchers.Default) {
        val collector = launch { ui.collect { } }
        try {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (!predicate(ui.value)) delay(POLL_MS)
                ui.value
            }
        } finally {
            collector.cancel()
        }
    }

    private companion object {
        const val ME = "me"
        const val PEER = "peer"
        const val CID = "g1"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
