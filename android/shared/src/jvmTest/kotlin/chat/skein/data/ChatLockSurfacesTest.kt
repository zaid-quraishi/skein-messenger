package chat.skein.data

import chat.skein.AppContainer
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A locked chat is hidden from every surface, not only the one written first. */
class ChatLockSurfacesTest {

    /**
     * A platform whose device credential always says yes, so these tests are about the FILTER
     * rather than about the prompt (ChatLockRepositoryTest covers the prompt).
     */
    private class LockablePlatform : TestPlatform() {
        override val deviceAuth: DeviceAuth = object : DeviceAuth {
            override val available = true
            override suspend fun authenticate() = true
        }
    }

    private fun container(): AppContainer = AppContainer(LockablePlatform())

    private suspend fun seed(c: AppContainer, id: String, title: String) {
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = id,
                type = "group",
                title = title,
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
                membersCanEditInfo = 0,
                request = 0,
                pending = 0,
            )
            c.db.participantQueries.upsertRosterMember(id, ME, "member", 1_000)
        }
    }

    @Test
    fun `the chat list drops a locked conversation and the locked view is its complement`() = runTest {
        val c = container()
        seed(c, "1", "Open")
        seed(c, "2", "Secret")

        assertEquals(
            listOf("1", "2"),
            c.conversations.chatListFlow(ME).first().map { it.id }.sorted(),
        )

        assertTrue(c.chatLock.setLocked("2", locked = true))

        assertEquals(listOf("1"), c.conversations.chatListFlow(ME).first().map { it.id })
        assertEquals(
            listOf("2"),
            c.conversations
                .chatListFlow(ME, lockedChats = ConversationRepository.LockedChats.Only)
                .first()
                .map { it.id },
        )
    }

    @Test
    fun `search cannot find a locked conversation by its title`() = runTest {
        val c = container()
        seed(c, "1", "Open")
        seed(c, "2", "Secret")
        c.session.save("t", ME, "d1")

        assertEquals(listOf("2"), c.search.titleMatches("Secret").first().map { it.id })

        assertTrue(c.chatLock.setLocked("2", locked = true))

        // The title that matched a moment ago now matches nothing — the same query, the same
        // corpus, and the only difference is the lock.
        assertEquals(emptyList(), c.search.titleMatches("Secret").first().map { it.id })
        // And an unlocked conversation is untouched, so this is a filter and not an outage.
        assertEquals(listOf("1"), c.search.titleMatches("Open").first().map { it.id })
    }

    @Test
    fun `unlocking restores every surface, so the lock hides rather than deletes`() = runTest {
        val c = container()
        seed(c, "2", "Secret")
        c.session.save("t", ME, "d1")

        assertTrue(c.chatLock.setLocked("2", locked = true))
        assertEquals(emptyList(), c.conversations.chatListFlow(ME).first().map { it.id })

        assertTrue(c.chatLock.setLocked("2", locked = false))

        assertEquals(listOf("2"), c.conversations.chatListFlow(ME).first().map { it.id })
        assertEquals(listOf("2"), c.search.titleMatches("Secret").first().map { it.id })
    }

    @Test
    fun `a locked id whose conversation is gone is pruned rather than left as a phantom`() = runTest {
        val c = container()
        seed(c, "1", "Open")

        assertTrue(c.chatLock.setLocked("1", locked = true))
        c.write.write { c.db.conversationQueries.deleteById("1") }

        c.chatLock.load { ids -> c.conversations.existingIds(ids) }

        // Otherwise the "Locked chats" row advertises a count for something that can never be
        // opened, and therefore never unlocked, because unlocking is reached THROUGH it.
        assertEquals(emptySet(), c.chatLock.locked.value)
    }

    private companion object {
        const val ME = "1"
    }
}
