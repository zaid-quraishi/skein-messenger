package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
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

class UnreadChipCountTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun AppContainer.conversation(id: String, unread: Long = 0, mutedUntil: Long? = null, marked: Boolean = false) =
        write.transaction {
            db.conversationQueries.upsertConversation(
                id = id, type = "dm", title = id, avatarUrl = null, lastSeq = unread, lastRev = 0,
                lastMessageAt = 1_000, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
            )
            db.participantQueries.upsertParticipant(id, ME, "member", 0, 0, null, 0, null)
            if (mutedUntil != null) db.participantQueries.setMuted(mutedUntil, id, ME)
            if (marked) db.conversationQueries.setMarkedUnread(1, id)
        }

    private suspend fun ChatListViewModel.await(predicate: (ChatListUi) -> Boolean): ChatListUi = withContext(Dispatchers.Default) {
        val collector = launch { ui.collect { } }
        try {
            withTimeout(5_000) {
                while (!predicate(ui.value)) delay(5)
                ui.value
            }
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `the chip counts the Unread tab's rows, muted and marked chats included`() = runTest {
        val c = AppContainer(TestPlatform())
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.conversation("plain", unread = 3)
        c.conversation("muted", unread = 2, mutedUntil = Long.MAX_VALUE)
        c.conversation("marked", marked = true)
        c.conversation("read")

        val vm = screens.open(ChatListViewModel(c))
        val all = vm.await { it.loaded && it.rows.size == 4 }
        assertEquals(3L, all.unreadChats, "plain, muted and marked: three chats, not 5 messages")

        vm.selectTab(ChatTab.Unread)
        val tab = vm.await { it.tab == ChatTab.Unread }
        assertEquals(all.unreadChats, tab.rows.size.toLong(), "a tap shows exactly that many rows")
    }

    private companion object {
        const val ME = "me"
    }
}
