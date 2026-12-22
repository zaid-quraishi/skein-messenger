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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MuteExpiryTickTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a mute that runs out reads unmuted with no change to the row`() = runTest {
        val platform = TestPlatform()
        val c = AppContainer(platform)
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        val now = platform.clock.nowMillis()
        c.write.transaction {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "dm", title = "x", avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = 1_000, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 0, pending = 0,
            )
            c.db.participantQueries.upsertParticipant(CID, ME, "member", 0, 0, null, 0, null)
            c.db.participantQueries.setMuted(now + 1_000, CID, ME)
        }
        val vm = screens.open(ChatListViewModel(c))

        val muted = withContext(Dispatchers.Default) {
            val collector = launch { vm.ui.collect { } }
            try {
                withTimeoutOrNull(5_000) { while (!vm.ui.value.loaded) delay(5) }
                val before = vm.ui.value.let { ui -> ui.muted(ui.rows.single()) }
                platform.clock.advanceBy(2_000)
                val after = withTimeoutOrNull(5_000) {
                    while (vm.ui.value.let { ui -> ui.muted(ui.rows.single()) }) delay(20)
                    false
                } ?: true
                before to after
            } finally {
                collector.cancel()
            }
        }

        assertTrue(muted.first, "seed check: muted for another second")
        assertFalse(muted.second, "once its end has passed, the row reads unmuted by itself")
    }

    private companion object {
        const val ME = "me"
        const val CID = "m1"
    }
}
