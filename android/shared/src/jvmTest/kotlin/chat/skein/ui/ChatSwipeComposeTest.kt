package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
class ChatSwipeComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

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
            c.group("a", "Asha", lastSeq = UNREAD)
            c.group("b", "Bina", lastSeq = 0)
        }
        return c
    }

    private suspend fun AppContainer.group(id: String, title: String, lastSeq: Long) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "group", title = title, avatarUrl = null, lastSeq = lastSeq, lastRev = 0,
            lastMessageAt = null, preview = null, senderId = null, memberCount = 2, minReadSeq = null,
            minDeliveredSeq = null, folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
        )
        db.participantQueries.upsertParticipant(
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

    private fun ComposeUiTest.open(rtl: Boolean = false): AppContainer {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))
        setContent { harness.Frame(rtl = rtl) { ChatListScreen(vm, onOpenConversation = {}, onOpenSettings = {}) } }
        waitUntil("the rows", WAIT_MS) { listOf("Asha", "Bina").all { onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } }
        return c
    }

    /**
     * Drags [title]'s row by [fraction] of its width (negative is left), centred on the screen
     * so it starts and ends clear of the edges, then holds still before lifting, so the
     * outcome is the position's and not a fling's.
     */
    private fun ComposeUiTest.drag(title: String, fraction: Float) {
        val y = onNodeWithText(title).fetchSemanticsNode().boundsInRoot.center.y
        onRoot().performTouchInput {
            val from = Offset(width * (1f - fraction) / 2f, y)
            down(from)
            repeat(STEPS) { i ->
                advanceEventTime(FRAME_MS)
                moveTo(from + Offset(width * fraction * (i + 1) / STEPS, 0f))
            }
            advanceEventTime(HOLD_MS)
            up()
        }
        waitForIdle()
    }

    private fun AppContainer.archived(id: String) = db.conversationQueries.byId(id).executeAsOne().archived_at != null

    private fun AppContainer.readTo(id: String) = db.conversationQueries.byId(id).executeAsOne().local_read_seq

    @Test
    fun `a swipe towards the start archives once, says so, and Undo unarchives`() = runComposeUiTest {
        val c = open()
        drag("Asha", -PAST)
        waitUntil("archived", WAIT_MS) { c.archived("a") }
        waitUntil("the snackbar", WAIT_MS) { onAllNodesWithText("Chat archived").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(HapticFeedbackType.GestureThresholdActivate), harness.haptics.events, "one haptic at the threshold")
        mainClock.advanceTimeBy(UNDO_STILL_THERE_MS)
        onNodeWithText("Undo").performClick()
        waitUntil("unarchived", WAIT_MS) { !c.archived("a") }
        assertEquals(false, c.archived("b"))
    }

    @Test
    fun `a swipe towards the end on an unread chat marks it read`() = runComposeUiTest {
        val c = open()
        drag("Asha", PAST)
        waitUntil("read to the end", WAIT_MS) { c.readTo("a") == UNREAD }
        assertEquals(false, c.archived("a"))
        onAllNodesWithText("Chat archived").assertCountEquals(0)
    }

    @Test
    fun `a short swipe does nothing`() = runComposeUiTest {
        val c = open()
        drag("Asha", -SHORT)
        drag("Asha", SHORT)
        waitForIdle()
        assertEquals(false, c.archived("a"))
        assertEquals(0L, c.readTo("a"))
        assertEquals(emptyList(), harness.haptics.events)
    }

    @Test
    fun `while chats are selected a swipe does nothing`() = runComposeUiTest {
        val c = open()
        onNodeWithText("Bina").performTouchInput { longClick() }
        waitForIdle()
        drag("Asha", -PAST)
        drag("Asha", PAST)
        waitForIdle()
        assertEquals(false, c.archived("a"))
        assertEquals(0L, c.readTo("a"))
    }

    @Test
    fun `in RTL a swipe towards the start is a swipe right, and archives`() = runComposeUiTest {
        val c = open(rtl = true)
        drag("Asha", PAST)
        waitUntil("archived", WAIT_MS) { c.archived("a") }
        assertEquals(0L, c.readTo("a"), "towards the end is the other gesture")
    }

    @Test
    fun `the row TalkBack focuses holds both as custom accessibility actions`() = runComposeUiTest {
        open()
        assertEquals(listOf("Archive", "Mark as read"), rowActions("Asha"))
        onNode(hasClickAction() and hasText("Bina")).performTouchInput { longClick() }
        waitForIdle()
        assertEquals(emptyList(), rowActions("Asha"), "none while chats are selected")
    }

    /**
     * The custom actions on the merged, clickable node that reads [title]: the one TalkBack
     * focuses.
     */
    private fun ComposeUiTest.rowActions(title: String): List<String> =
        onNode(hasClickAction() and hasText(title)).fetchSemanticsNode().config
            .getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    private companion object {
        const val ME = "me"
        const val UNREAD = 3L
        const val WAIT_MS = 5_000L
        const val PAST = 0.6f
        const val SHORT = 0.15f
        const val STEPS = 10
        const val FRAME_MS = 16L
        const val HOLD_MS = 300L
        const val UNDO_STILL_THERE_MS = 6_000L
    }
}
