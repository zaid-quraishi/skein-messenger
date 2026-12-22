package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ArchivedBackComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()
    private var left = 0

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private fun signedIn(): AppContainer {
        val platform = TestPlatform()
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = ME, deviceId = "d1")
            for ((id, title, archivedAt) in listOf(Triple("a", "Asha", null), Triple("m", "Meera", 1_000L))) {
                c.write.write {
                    c.db.conversationQueries.upsertConversation(
                        id = id, type = "group", title = title, avatarUrl = null, lastSeq = 0, lastRev = 0,
                        lastMessageAt = null, preview = null, senderId = null, memberCount = 2, minReadSeq = null,
                        minDeliveredSeq = null, folderId = null, archivedAt = archivedAt, disappearSeconds = null,
                        membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
                    )
                    c.db.participantQueries.upsertParticipant(
                        cid = id,
                        userId = ME,
                        role = "member",
                        joinedAt = 0,
                        lastReadSeq = 0,
                        lastReadAt = null,
                        lastDeliveredSeq = 0,
                        lastDeliveredAt = null,
                    )
                }
            }
        }
        return c
    }

    @Test
    fun `Back on the Archived list returns to All and the app stays open`() = runComposeUiTest {
        val vm = screens.open(ChatListViewModel(signedIn()))
        setContent { harness.Frame(onBack = { left++ }) { ChatListScreen(vm, onOpenConversation = {}, onOpenSettings = {}) } }
        waitUntil("the list", WAIT_MS) { onAllNodesWithText("Asha").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Archived").performClick()
        waitUntil("the Archived list", WAIT_MS) {
            vm.ui.value.tab == ChatTab.Archived &&
                onAllNodesWithText("Meera").fetchSemanticsNodes().isNotEmpty()
        }

        harness.back.pressBack()
        waitForIdle()

        assertEquals(0, left, "Back does not leave the app")
        waitUntil("Back returns to All", WAIT_MS) { vm.ui.value.tab == ChatTab.All }
    }

    private companion object {
        const val ME = "me"
        const val WAIT_MS = 5_000L
    }
}
