package chat.skein.ui

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.platform.DeviceAuth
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ChatSelectionComposeTest {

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

    /** A device credential the test turns on and off, counting its prompts. */
    private class LockPlatform : TestPlatform() {
        var available = true
        var prompts = 0

        override val deviceAuth: DeviceAuth = object : DeviceAuth {
            override val available get() = this@LockPlatform.available

            override suspend fun authenticate(): Boolean {
                prompts++
                return true
            }
        }
    }

    private fun signedIn(platform: TestPlatform = TestPlatform()): AppContainer {
        platform.handler = { respondError(HttpStatusCode.ServiceUnavailable) }
        val c = AppContainer(platform).also { booted += it }
        runBlocking {
            c.session.save(token = "t", userId = ME, deviceId = "d1")
            CHATS.forEach { (id, title) -> c.group(id, title) }
            c.write.write { c.db.folderQueries.insertFolder(WORK, "Work", 0) }
        }
        return c
    }

    private suspend fun AppContainer.group(id: String, title: String) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "group", title = title, avatarUrl = null, lastSeq = 0, lastRev = 0,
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

    private fun ComposeUiTest.open(platform: TestPlatform = TestPlatform(), seed: suspend AppContainer.() -> Unit = {}): AppContainer {
        val c = signedIn(platform)
        runBlocking { c.seed() }
        val vm = screens.open(ChatListViewModel(c))
        setContent { harness.Frame(onBack = { left++ }) { ChatListScreen(vm, onOpenConversation = {}, onOpenSettings = {}) } }
        waitUntil("the rows", WAIT_MS) { CHATS.values.all { onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } }
        return c
    }

    private fun ComposeUiTest.count() = onNodeWithTag(SelectionTags.COUNT)

    @Test
    fun `a long-press shows the bar with 1 and opens no popup over the row`() = runComposeUiTest {
        open()
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onAllNodesWithText("Mark as unread").assertCountEquals(0)
        onAllNodesWithText("Move to folder").assertCountEquals(0)
        count().assertTextEquals("1")
        assertEquals(listOf(HapticFeedbackType.LongPress), harness.haptics.events)
    }

    @Test
    fun `a tap in selection mode adds a second chat`() = runComposeUiTest {
        open()
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        waitForIdle()
        count().assertTextEquals("2")
    }

    @Test
    fun `Move to folder with two selected files each on OK`() = runComposeUiTest {
        val c = open()
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Move to folder").performClick()
        // The folder's tab says "Work" too; the dialog's radio row is the one.
        onNode(hasText("Work") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("OK").performClick()
        waitUntil("both filed", WAIT_MS) {
            listOf("a", "b").all { c.db.conversationQueries.byId(it).executeAsOne().folder_id == WORK }
        }
        assertEquals(null, c.db.conversationQueries.byId("c").executeAsOne().folder_id, "the one not selected stays")
        onAllNodesWithTag(SelectionTags.COUNT).assertCountEquals(0)
    }

    @Test
    fun `Move to folder with chats in different folders checks nothing until a choice`() = runComposeUiTest {
        val c = open {
            write.write {
                db.folderQueries.insertFolder(FAMILY, "Family", 1)
                db.conversationQueries.setFolderLocal(WORK, "a")
                db.conversationQueries.setFolderLocal(FAMILY, "b")
            }
        }
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Move to folder").performClick()
        waitForIdle()

        for (row in listOf("None", "Work", "Family")) onNode(hasText(row) and hasAnyAncestor(isDialog())).assertIsNotSelected()
        onNodeWithText("OK").assertIsNotEnabled()

        onNode(hasText("Work") and hasAnyAncestor(isDialog())).performClick()
        onNodeWithText("OK").assertIsEnabled().performClick()
        waitUntil("both filed in Work", WAIT_MS) {
            listOf("a", "b").all { c.db.conversationQueries.byId(it).executeAsOne().folder_id == WORK }
        }
    }

    private fun AppContainer.archived(id: String): Boolean = db.conversationQueries.byId(id).executeAsOne().archived_at != null

    @Test
    fun `Archive from the bar says how many were archived, and Undo brings them all back`() = runComposeUiTest {
        val c = open()
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        onNodeWithContentDescription("Archive").performClick()
        waitUntil("both archived", WAIT_MS) { listOf("a", "b").all { c.archived(it) } }
        waitUntil("the snackbar says 2", WAIT_MS) { onAllNodesWithText("2 chats archived").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Undo").performClick()
        waitUntil("both are back", WAIT_MS) { listOf("a", "b").none { c.archived(it) } }
        assertFalse(c.archived("c"), "the one not selected was never touched")
    }

    @Test
    fun `Unarchive from the Archived tab says so, and Undo archives them again`() = runComposeUiTest {
        val c = open()
        runBlocking {
            c.write.write {
                c.db.conversationQueries.setArchivedLocal(1L, "a")
                c.db.conversationQueries.setArchivedLocal(1L, "b")
            }
        }
        waitUntil("the Archived row", WAIT_MS) { onAllNodesWithText("Archived").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Archived").performClick()
        waitUntil("the archived rows", WAIT_MS) { onAllNodesWithText("Asha").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        onNodeWithContentDescription("Unarchive").performClick()
        waitUntil("both unarchived", WAIT_MS) { listOf("a", "b").none { c.archived(it) } }
        waitUntil("the snackbar says 2", WAIT_MS) { onAllNodesWithText("2 chats unarchived").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Undo").performClick()
        waitUntil("both archived again", WAIT_MS) { listOf("a", "b").all { c.archived(it) } }
    }

    @Test
    fun `Undo in Locked chats puts back only what Archive changed`() = runComposeUiTest {
        val c = signedIn(LockPlatform())
        runBlocking {
            assertTrue(c.chatLock.setLocked("a", locked = true))
            assertTrue(c.chatLock.setLocked("b", locked = true))
            c.write.write { c.db.conversationQueries.setArchivedLocal(1L, "b") }
        }
        val vm = screens.open(ChatListViewModel(c))
        setContent { harness.Frame { LockedChatsScreen(vm, onBack = {}, onOpenConversation = {}) } }
        waitUntil("the locked rows", WAIT_MS) { listOf("Asha", "Bina").all { onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() } }
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithText("Bina").performClick()
        onNodeWithContentDescription("Archive").performClick()
        waitUntil("a archived", WAIT_MS) { c.archived("a") }
        waitUntil("the snackbar says one", WAIT_MS) { onAllNodesWithText("Chat archived").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, onAllNodesWithText("2 chats archived").fetchSemanticsNodes().size)
        onNodeWithText("Undo").performClick()
        waitUntil("a is back", WAIT_MS) { !c.archived("a") }
        waitForIdle()
        assertTrue(c.archived("b"), "b was archived before Archive, and Undo leaves it so")
    }

    @Test
    fun `Archive in Locked chats on an archived chat says nothing and offers no Undo`() = runComposeUiTest {
        val c = signedIn(LockPlatform())
        runBlocking {
            assertTrue(c.chatLock.setLocked("b", locked = true))
            c.write.write { c.db.conversationQueries.setArchivedLocal(1L, "b") }
        }
        val vm = screens.open(ChatListViewModel(c))
        setContent { harness.Frame { LockedChatsScreen(vm, onBack = {}, onOpenConversation = {}) } }
        waitUntil("the locked row", WAIT_MS) { onAllNodesWithText("Bina").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Bina").performTouchInput { longClick() }
        waitForIdle()
        onNodeWithContentDescription("Archive").performClick()
        waitUntil("the selection ends", WAIT_MS) { vm.selection.value.isEmpty() }
        // The words would follow the write within this second; none may come.
        val said = runCatching {
            waitUntil(timeoutMillis = 1_500) { onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty() }
        }.isSuccess
        assertFalse(said, "no snackbar, no Undo")
        assertEquals(0, onAllNodesWithText("Chat archived").fetchSemanticsNodes().size)
        assertEquals(1L, c.db.conversationQueries.byId("b").executeAsOne().archived_at, "b stays archived as it was")
    }

    @Test
    fun `a draft line is isolated once while the draft does not change`() = runComposeUiTest {
        val c = open()
        runBlocking { c.conversations.setDraft("a", "see https://example.com/x soon") }
        waitUntil("the draft line", WAIT_MS) { onAllNodesWithText("see", substring = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        val start = isolateCalls
        repeat(20) { n ->
            runBlocking { c.conversations.setMutedLocal("b", ME, if (n % 2 == 0) Long.MAX_VALUE else null) }
            waitForIdle()
        }
        assertEquals(0, isolateCalls - start, "the unchanged draft is not isolated again")
    }

    private fun ComposeUiTest.openOverflowOn(vararg names: String) {
        onNodeWithText(names.first()).performTouchInput { longClick() }
        waitForIdle()
        names.drop(1).forEach { onNodeWithText(it).performClick() }
        onNodeWithContentDescription("More").performClick()
        waitForIdle()
    }

    @Test
    fun `Lock chat locks the one selected chat, once, and ends the selection`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = open(platform)
        openOverflowOn("Asha")

        onNode(hasText("Lock chat") and hasClickAction()).assertIsEnabled().performClick()
        waitUntil("a is locked", WAIT_MS) { c.chatLock.locked.value == setOf("a") }
        waitUntil("the selection ends", WAIT_MS) { onAllNodesWithTag(SelectionTags.COUNT).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, platform.prompts, "one prompt")
    }

    @Test
    fun `without a screen lock, Lock chat is off and says why`() = runComposeUiTest {
        val platform = LockPlatform().apply { available = false }
        open(platform)
        openOverflowOn("Asha")

        onNode(hasText("Lock chat") and hasClickAction()).assertIsNotEnabled()
        onAllNodesWithText("Set a screen lock on this device to lock chats.").assertCountEquals(1)
    }

    @Test
    fun `with two selected there is no Lock chat`() = runComposeUiTest {
        open(LockPlatform())
        openOverflowOn("Asha", "Bina")

        onAllNodesWithText("Lock chat").assertCountEquals(0)
    }

    @Test
    fun `Unlock chat on the Locked screen unlocks it and ends the selection`() = runComposeUiTest {
        val platform = LockPlatform()
        val c = signedIn(platform)
        runBlocking { assertTrue(c.chatLock.setLocked("a", locked = true)) }
        val vm = screens.open(ChatListViewModel(c))
        setContent { harness.Frame { LockedChatsScreen(vm, onBack = {}, onOpenConversation = {}) } }
        waitUntil("the locked row", WAIT_MS) { onAllNodesWithText("Asha").fetchSemanticsNodes().isNotEmpty() }
        openOverflowOn("Asha")

        onNode(hasText("Unlock chat") and hasClickAction()).assertIsEnabled().performClick()
        waitUntil("a is unlocked", WAIT_MS) { c.chatLock.locked.value.isEmpty() }
        waitUntil("the selection ends", WAIT_MS) { vm.selection.value.isEmpty() }
    }

    @Test
    fun `Back clears the selection and the app stays open`() = runComposeUiTest {
        open()
        onNodeWithText("Asha").performTouchInput { longClick() }
        waitForIdle()
        count().assertTextEquals("1")
        harness.back.pressBack()
        waitForIdle()
        onAllNodesWithTag(SelectionTags.COUNT).assertCountEquals(0)
        assertEquals(0, left, "Back is the selection's, not the screen's")
        harness.back.pressBack()
        waitForIdle()
        assertEquals(1, left, "with nothing selected, Back leaves as before")
    }

    private companion object {
        const val ME = "me"
        const val WORK = "7"
        const val FAMILY = "8"
        const val WAIT_MS = 5_000L
        val CHATS = mapOf("a" to "Asha", "b" to "Bina", "c" to "Chen")
    }
}
