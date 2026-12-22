package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.data.AppLockSlot
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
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
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DecoyLockedCountLeakTest {

    private val screens = TestScreens()

    private class LockablePlatform : TestPlatform() {
        override val deviceAuth: DeviceAuth = object : DeviceAuth {
            override val available = true
            override suspend fun authenticate() = true
        }
    }

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private suspend fun awaitLockState(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { c.lockState.first { it == expected } } }

    @Test
    fun `the locked-chats count is omitted under decoy, even though the real set was loaded earlier in this process`() = runTest {
        val c = AppContainer(LockablePlatform())
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = "secret", type = "dm", title = "secret", avatarUrl = null, lastSeq = 3, lastRev = 0,
                lastMessageAt = 1_000, preview = null, senderId = null, memberCount = null,
                minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null,
                request = 0, pending = 0,
            )
            c.db.participantQueries.upsertParticipant(
                cid = "secret",
                userId = "me",
                role = "member",
                joinedAt = 0,
                lastReadSeq = 0,
                lastReadAt = null,
                lastDeliveredSeq = 0,
                lastDeliveredAt = null,
            )
        }

        c.appLock.set("111111")
        c.appLock.setDecoy("222222")

        // Real unlock: loads `chatLock.locked` via `resumeSpine()`, exactly as a cold boot
        // would.
        assertEquals(chat.skein.Route.Locked, c.chatListOrGate())
        val real = c.unlock("111111")
        assertIs<chat.skein.data.AppLockVerifyResult.Matched>(real)
        awaitLockState(c, LockState.Real)
        assertTrue(c.chatLock.setLocked("secret", locked = true), "the lock must actually be set before this test proves anything")
        assertEquals(1, c.chatLock.locked.value.size, "seed check: the real session sees the lock it just set")
        val realVm = screens.open(ChatListViewModel(c))
        assertEquals(0L, realVm.ui.await { it.loaded }.unreadChats, "a locked chat's unread is not on the Unread chip")

        c.relock()
        awaitLockState(c, LockState.Locked)

        val decoy = c.unlock("222222")
        assertIs<chat.skein.data.AppLockVerifyResult.Matched>(decoy)
        assertEquals(AppLockSlot.Decoy, decoy.slot)
        awaitLockState(c, LockState.Decoy)

        // The in-memory set was never cleared by the relock or the decoy entry.
        assertEquals(1, c.chatLock.locked.value.size, "the repository itself is unchanged by design; the LEAK is downstream of it")

        val vm = screens.open(ChatListViewModel(c))
        val ui = vm.ui.await { it.loaded }

        assertEquals(0, ui.lockedCount, "a decoy session must never report that hidden chats exist")
        assertEquals(0L, ui.unreadChats, "and the Unread chip reads 0 under decoy")
    }

    private suspend fun <T> kotlinx.coroutines.flow.StateFlow<T>.await(predicate: (T) -> Boolean): T = coroutineScope {
        val flow = this@await
        val collector = launch { flow.collect { } }
        try {
            withContext(Dispatchers.Default) {
                withTimeout(5.seconds) {
                    while (!predicate(flow.value)) kotlinx.coroutines.delay(5L)
                    flow.value
                }
            }
        } finally {
            collector.cancel()
        }
    }
}
