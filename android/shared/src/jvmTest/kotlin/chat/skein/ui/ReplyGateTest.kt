package chat.skein.ui

import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ReplyGateTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun AppContainer.group(membersCanSend: Long) = write.write {
        db.conversationQueries.upsertConversation(
            id = HARNESS_CID, type = "group", title = "Notices", avatarUrl = null, lastSeq = 2, lastRev = 2,
            lastMessageAt = 1_000, preview = null, senderId = "peer", memberCount = 2, minReadSeq = 0,
            minDeliveredSeq = 0, folderId = null, archivedAt = null, disappearSeconds = null,
            membersCanSend = membersCanSend, membersCanEditInfo = 0, request = 0, pending = 0,
        )
        db.participantQueries.upsertRosterMember(HARNESS_CID, HARNESS_ME, "member", 1)
        db.participantQueries.upsertRosterMember(HARNESS_CID, "peer", "admin", 1)
    }

    private suspend fun until(what: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(WAIT_MS) { while (!what()) delay(POLL_MS) }
    }

    @Test
    fun `a held reply target goes when the group turns admins-only`() = runTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "first"), wire(2, body = "second"))) }
        c.group(membersCanSend = 1)
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        vm.viewModelScope.launch { vm.state.collect {} }
        vm.viewModelScope.launch { vm.mayReply.collect {} }
        until { vm.state.value.bubbles.size == 2 && vm.mayReply.value }

        vm.replyTo(vm.state.value.bubbles.first { it.serverId == "srv-1" })
        assertEquals("srv-1", vm.replyTo.value?.messageId)

        c.group(membersCanSend = 0)
        until { vm.replyTo.value == null }
        assertNull(vm.replyTo.value, "the target the composer can no longer show is dropped")
        assertFalse(vm.mayReply.value)

        vm.replyTo(vm.state.value.bubbles.first { it.serverId == "srv-2" })
        assertNull(vm.replyTo.value, "and no new one is set")
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
