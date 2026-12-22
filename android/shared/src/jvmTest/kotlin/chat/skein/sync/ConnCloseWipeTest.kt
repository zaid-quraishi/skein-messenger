package chat.skein.sync

import chat.skein.AppContainer
import chat.skein.net.SocketEvent
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnCloseWipeTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cancelBooted() = booted.forEach { it.appScope.cancel() }

    private fun container(): AppContainer = AppContainer(TestPlatform()).also { booted += it }

    private suspend fun seeded(c: AppContainer) {
        c.write.transaction {
            c.db.conversationQueries.insertStubIfAbsent("conv1", "dm")
            c.db.userQueries.upsertUser("peer", "peer", "Peer", null, null, 0L)
            c.db.messageQueries.insertPending("m1", "conv1", "me", null, "still here", 500)
        }
        assertEquals(
            listOf("conv1"),
            c.conversations.chatListFlow("me").first().map { it.id },
            "the seed did not take, so the assertion after ConnClose proves nothing",
        )
    }

    @Test
    fun `a revocation from another device wipes the handset, not just the credential`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        seeded(c)

        c.applier.apply(SocketEvent.ConnClose(reason = "revoked"))

        assertNull(c.session.peek(), "the credential is gone, exactly as `clear()` also did")
        assertEquals(
            emptyList(),
            c.conversations.chatListFlow("me").first(),
            "the account's local copy must go with a revocation, not merely the credential " +
                "(decision 6) — this is what would still show `conv1` if `ConnClose` " +
                "still called `session.clear()`",
        )
    }

    @Test
    fun `a throttle-induced close keeps the store and the outbox, and only a real revocation wipes`() = runTest {
        val c = container()
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        seeded(c)
        c.outbox.enqueue("message.send", "client-1", "conv1", "{}")
        assertTrue(c.outbox.hasQueued(), "the seed did not take, so the assertion after ConnClose proves nothing")

        c.applier.apply(SocketEvent.ConnClose(reason = "client_errors"))

        assertNull(c.session.peek(), "the credential must still go — the device is unauthenticated either way")
        assertEquals(
            listOf("conv1"),
            c.conversations.chatListFlow("me").first().map { it.id },
            "a throttle close is not a revocation: the " +
                "account's local copy must be KEPT, not wiped",
        )
        assertTrue(
            c.outbox.hasQueued(),
            "the queued outbox row must survive a throttle close so it can drain after re-authentication",
        )
    }
}
