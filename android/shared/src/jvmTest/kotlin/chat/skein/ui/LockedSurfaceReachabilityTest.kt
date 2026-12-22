package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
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
import kotlin.test.assertTrue

/**
 * A locked conversation is reachable, which is the one property the locked surface exists to
 * provide and the only place in the product that provides it.
 *
 * Unlocking is reached through the locked list: the gesture lives in the conversation's own
 * overflow menu, so a locked row that is on no list cannot be opened, and a row that cannot be
 * opened cannot be unlocked. There is no other door — no long-press on a destination, no
 * settings screen listing locked chats by id.
 */
class LockedSurfaceReachabilityTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    /**
     * A device credential that always says yes, so these cases are about the MERGE rather than
     * about the prompt (`ChatLockRepositoryTest` covers the prompt).
     */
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

    /**
     * The count and the list are one set. Three locked conversations, each on a different side
     * of the two axes that can move a row off the ordinary chat list, and every one of them is
     * on the locked surface.
     *
     * The last assertion is the one that generalises: `lockedCount` is `chatLock.locked.size`
     * — every id this device holds a lock for, unfiltered — so comparing it against the rows
     * is the whole invariant, and a fourth axis added later fails here without anybody
     * thinking to add a case for it.
     */
    @Test
    fun `every locked conversation is on the locked surface, whatever else it is`() = runTest {
        val c = signedIn()
        c.conversation("open")
        c.conversation("plain")
        c.conversation("filedAway", archivedAt = 5_000, lastMessageAt = 1_000)
        c.conversation("asks", request = 1)

        assertTrue(c.chatLock.setLocked("plain", locked = true))
        assertTrue(c.chatLock.setLocked("filedAway", locked = true))
        assertTrue(c.chatLock.setLocked("asks", locked = true))

        val vm = screens.open(ChatListViewModel(c))
        val locked = vm.lockedRows.await { it.size == 3 }
        val ui = vm.ui.await { it.loaded && it.lockedCount == 3 }

        assertEquals(
            listOf("asks", "filedAway", "plain"),
            locked.map { it.id }.sorted(),
            "an archived one and a request one, or the lock is a way to lose a conversation",
        )
        assertTrue(locked.none { it.id == "open" }, "and it is the complement of the ordinary list, not a copy of it")
        assertEquals(
            ui.lockedCount,
            locked.size,
            "the destination's number is what the destination opens onto — a row it counts and cannot show is unreachable",
        )
    }

    /**
     * The gesture itself, taken where the product offers it: `ChatLockMenuItem` renders
     * unconditionally in an open conversation's overflow menu, and an open REQUEST draws that
     * same menu.
     *
     * Both directions are asserted, because "hidden here, listed there" is the contract and
     * only the pair states it: Requests must drop the row (it asks for no credential, so a
     * locked conversation reappearing there would be the lock leaking) and the locked surface
     * must hold it.
     */
    @Test
    fun `locking a request takes it off Requests and puts it on the locked surface`() = runTest {
        val c = signedIn()
        c.conversation("asks", request = 1)

        val vm = screens.open(ChatListViewModel(c))
        assertEquals(listOf("asks"), vm.requestRows.await { it.size == 1 }.map { it.id })

        assertTrue(c.chatLock.setLocked("asks", locked = true))

        assertEquals(emptyList(), vm.requestRows.await { it.isEmpty() }.map { it.id }, "no surface that asks for no credential")
        assertEquals(
            listOf("asks"),
            vm.lockedRows.await { it.size == 1 }.map { it.id },
            "the one surface behind the credential, or the conversation is gone for good",
        )

        assertTrue(c.chatLock.setLocked("asks", locked = false))

        assertEquals(listOf("asks"), vm.requestRows.await { it.size == 1 }.map { it.id }, "the lock hid it, it did not answer it")
        assertEquals(emptyList(), vm.lockedRows.await { it.isEmpty() }.map { it.id })
    }

    @Test
    fun `a locked chat moving between the archive arms is listed once in every emission`() = runTest {
        val c = signedIn()
        c.conversation("moving")
        c.conversation("still")
        assertTrue(c.chatLock.setLocked("moving", locked = true))
        assertTrue(c.chatLock.setLocked("still", locked = true))
        val vm = screens.open(ChatListViewModel(c))
        vm.lockedRows.await { it.size == 2 }

        val doubled = mutableListOf<List<String>>()
        val watch = launch(Dispatchers.Unconfined) {
            vm.lockedRows.collect { rows ->
                val ids = rows.map { it.id }
                if (ids.size != ids.toSet().size) synchronized(doubled) { doubled += ids }
            }
        }
        repeat(FLIPS) { i ->
            val archive = i % 2 == 0
            assertTrue(c.conversations.setArchived("moving", archive))
            vm.lockedRows.await { rows -> rows.count { it.id == "moving" } == 1 && rows.size == 2 }
        }
        delay(SETTLE_MS)
        watch.cancel()
        assertEquals(emptyList(), synchronized(doubled) { doubled.toList() }, "a row listed twice is a duplicate key, and the list crashes")
    }

    private suspend fun signedIn(): AppContainer =
        AppContainer(LockablePlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    private suspend fun AppContainer.conversation(id: String, request: Long = 0, archivedAt: Long? = null, lastMessageAt: Long? = 1_000) =
        write.write {
            db.conversationQueries.upsertConversation(
                id = id, type = "dm", title = id, avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = lastMessageAt, preview = null, senderId = null,
                memberCount = null, minReadSeq = null, minDeliveredSeq = null,
                folderId = null, archivedAt = archivedAt, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = request, pending = 0,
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

    /**
     * [OrganisationViewModelTest]'s poll, widened to any of the screen's state flows: a
     * `WhileSubscribed` flow emits nothing until something collects it, so the collector is
     * what makes the value move at all.
     */
    private suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withContext(Dispatchers.Default) {
        val flow = this@await
        val collector = launch { flow.collect { } }
        try {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (!predicate(flow.value)) delay(POLL_MS)
                flow.value
            }
        } finally {
            collector.cancel()
        }
    }

    private companion object {
        const val ME = "me"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val FLIPS = 40
        const val SETTLE_MS = 200L
    }
}
