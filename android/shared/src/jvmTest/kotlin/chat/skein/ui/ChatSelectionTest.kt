package chat.skein.ui

import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChatSelectionTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun signedIn(): AppContainer = AppContainer(TestPlatform()).also { c ->
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        listOf("a", "b", "c").forEach { c.conversation(it) }
        c.write.write { c.db.folderQueries.insertFolder(WORK, "Work", 0) }
    }

    private suspend fun AppContainer.conversation(id: String) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "dm", title = id, avatarUrl = null, lastSeq = 0, lastRev = 0,
            lastMessageAt = null, preview = null, senderId = null, memberCount = null, minReadSeq = null,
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

    private suspend fun open(): ChatListViewModel {
        val vm = screens.open(ChatListViewModel(signedIn()))
        vm.await { it.loaded && it.rows.size == 3 }
        return vm
    }

    private fun ChatListViewModel.rows(vararg ids: String) = ui.value.rows.filter { it.id in ids }

    private fun ChatListViewModel.select(vararg ids: String) = ids.forEach(::toggleSelect)

    @Test
    fun `a tap toggles a chat in and out, and clearing empties it`() = runTest {
        val vm = open()
        vm.select("a", "b")
        assertEquals(setOf("a", "b"), vm.selection.value)
        vm.toggleSelect("a")
        assertEquals(setOf("b"), vm.selection.value)
        vm.clearSelection()
        assertEquals(emptySet(), vm.selection.value)
    }

    @Test
    fun `Pin pins each and ends the selection, and reads Unpin once every one is pinned`() = runTest {
        val vm = open()
        vm.select("a", "b")
        assertEquals(false, chatSelectionOffer(vm.rows("a", "b"), vm.ui.value).unpin)
        vm.pinSelected(vm.rows("a", "b"))
        assertEquals(emptySet(), vm.selection.value, "the selection ends")
        vm.await { ui -> ui.rows.filter { it.id in setOf("a", "b") }.all { it.pinned > 0 } }

        vm.select("a", "b")
        assertEquals(true, chatSelectionOffer(vm.rows("a", "b"), vm.ui.value).unpin)
        vm.pinSelected(vm.rows("a", "b"))
        vm.await { ui -> ui.rows.filter { it.id in setOf("a", "b") }.none { it.pinned > 0 } }
        assertEquals(0L, vm.rows("c").single().pinned, "the one not selected is untouched")
    }

    @Test
    fun `Mute mutes each, and Unmute when every one is muted`() = runTest {
        val vm = open()
        vm.select("a", "c")
        vm.muteSelected(FAR_FUTURE_MS)
        assertEquals(emptySet(), vm.selection.value)
        vm.await { ui -> ui.rows.filter { it.id in setOf("a", "c") }.all { ui.muted(it) } }
        assertTrue(vm.rows("b").none { vm.ui.value.muted(it) })

        vm.select("a", "c")
        assertEquals(true, chatSelectionOffer(vm.rows("a", "c"), vm.ui.value).unmute)
        vm.muteSelected(null)
        vm.await { ui -> ui.rows.filter { it.id in setOf("a", "c") }.none { ui.muted(it) } }
    }

    @Test
    fun `Archive archives each and ends the selection`() = runTest {
        val vm = open()
        vm.select("a", "b")
        vm.archiveSelected(true)
        assertEquals(emptySet(), vm.selection.value)
        vm.await { ui -> ui.rows.map { it.id } == listOf("c") && ui.archived.any }
    }

    @Test
    fun `Mark as unread marks each, and Mark as read is offered once any is marked`() = runTest {
        val vm = open()
        vm.select("a", "b")
        assertEquals(false, chatSelectionOffer(vm.rows("a", "b"), vm.ui.value).markRead)
        vm.markSelected(read = false)
        assertEquals(emptySet(), vm.selection.value)
        vm.await { ui -> ui.rows.filter { it.id in setOf("a", "b") }.all { it.marked_unread == 1L } }

        vm.select("a", "c")
        assertEquals(true, chatSelectionOffer(vm.rows("a", "c"), vm.ui.value).markRead)
        vm.markSelected(read = true)
        vm.await { ui -> ui.rows.single { it.id == "a" }.marked_unread == 0L }
    }

    @Test
    fun `Move to folder files each and ends the selection`() = runTest {
        val vm = open()
        vm.select("b", "c")
        vm.moveSelected(WORK)
        assertEquals(emptySet(), vm.selection.value)
        vm.selectTab(ChatTab.InFolder(WORK))
        vm.await { ui -> ui.rows.map { it.id }.toSet() == setOf("b", "c") }
    }

    /** Another device archives [id]: sync writes the row with an archive time. */
    private suspend fun AppContainer.archivedElsewhere(id: String) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "dm", title = id, avatarUrl = null, lastSeq = 0, lastRev = 0,
            lastMessageAt = null, preview = null, senderId = null, memberCount = null, minReadSeq = null,
            minDeliveredSeq = null, folderId = null, archivedAt = 1_000L, disappearSeconds = null,
            membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
        )
    }

    private suspend fun awaitSelection(vm: ChatListViewModel, want: Set<String>) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (vm.selection.value != want) delay(POLL_MS) }
        assertEquals(want, vm.selection.value)
    }

    @Test
    fun `a selected chat that leaves the list leaves the selection`() = runTest {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))
        vm.await { it.loaded && it.rows.size == 3 }
        vm.select("a", "b")

        c.archivedElsewhere("b")
        vm.await { ui -> ui.rows.none { it.id == "b" } }
        awaitSelection(vm, setOf("a"))

        vm.pinSelected(vm.rows("a"))
        vm.await { ui -> ui.rows.single { it.id == "a" }.pinned > 0 }
        vm.selectTab(ChatTab.Archived)
        vm.await { ui -> ui.rows.any { it.id == "b" } }
        assertEquals(0L, vm.ui.value.rows.single { it.id == "b" }.pinned, "the chat that left is not pinned")
    }

    @Test
    fun `the last selected chat leaving ends the selection`() = runTest {
        val c = signedIn()
        val vm = screens.open(ChatListViewModel(c))
        vm.await { it.loaded && it.rows.size == 3 }
        vm.select("c")

        c.archivedElsewhere("c")
        vm.await { ui -> ui.rows.none { it.id == "c" } }
        awaitSelection(vm, emptySet())
    }

    /**
     * The Locked screen shares the ViewModel: a locked chat selected there is on screen there.
     */
    @Test
    fun `a locked chat selected on the Locked screen stays selected`() = runTest {
        val c = AppContainer(
            object : TestPlatform() {
                override val deviceAuth: DeviceAuth = object : DeviceAuth {
                    override val available = true

                    override suspend fun authenticate() = true
                }
            },
        )
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        listOf("a", "b", "c").forEach { c.conversation(it) }
        assertTrue(c.chatLock.setLocked("b", locked = true))
        val vm = screens.open(ChatListViewModel(c))
        vm.await { it.loaded && it.rows.size == 2 }
        // The Locked screen watching its rows.
        val watching = vm.viewModelScope.launch(Dispatchers.Default) { vm.lockedRows.collect { } }
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.lockedRows.value.none { it.id == "b" }) delay(POLL_MS) }
        }

        vm.select("b")
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        watching.cancel()
        assertEquals(setOf("b"), vm.selection.value)
    }

    private suspend fun ChatListViewModel.await(predicate: (ChatListUi) -> Boolean): ChatListUi = withContext(Dispatchers.Default) {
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

        /** A folder id is a server number held as TEXT; `setFolder` refuses anything else. */
        const val WORK = "7"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 300L
        const val FAR_FUTURE_MS = 4_102_444_800_000L
    }
}
