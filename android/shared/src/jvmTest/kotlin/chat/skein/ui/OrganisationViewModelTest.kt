package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.NetworkStatus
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The tab strip, the Archived destination and the folder sheet. */
class OrganisationViewModelTest {

    /**
     * Ended in [removeMain] rather than dropped — see [TestScreens] for what dropping costs.
     */
    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * All · Unread · folders by `(position, id)`.
     *
     * The folder order is the server's `folders_user_idx` ordering and its reorder statement's
     * own `ORDER BY`, so two devices holding the same set render the same strip; the tie-break
     * on `id` is asserted with two folders at one position, which a partial reorder can
     * legitimately produce.
     */
    @Test
    fun `the strip is All and Unread and then the folders in position and id order`() = runTest {
        val c = signedIn()
        c.folder("2", "Work", position = 2)
        c.folder("1", "Family", position = 1)
        // Two at one position: what a partial reorder leaves behind, and what `id` breaks.
        c.folder("3", "Bills", position = 2)

        val ui = screens.open(ChatListViewModel(c)).await { it.loaded }

        assertEquals(listOf("Family", "Work", "Bills"), ui.folders.map { it.name }, "(position, id), not insertion order")
        assertEquals(ChatTab.All, ui.tab, "the strip opens on All")
        assertTrue(ui.folders.none { it.name == "All" || it.name == "Unread" }, "neither leading tab is a folder row")
    }

    /**
     * Selecting a tab changes the query's arguments and nothing else. A tab is a filter over
     * the one list, never a second ordering authority and never a second list.
     *
     * The folders, the badge and the archived aggregate are asserted byte-equal across the
     * switch, because "nothing else changed" is the claim and a strip that reloaded itself on
     * every tap would satisfy the row assertion alone.
     */
    @Test
    fun `selecting a folder tab filters to that folder and leaves everything else alone`() = runTest {
        val c = signedIn()
        c.folder("1", "Work")
        c.folder("2", "Family")
        c.conversation("in-work", folderId = "1", unread = 1)
        c.conversation("in-family", folderId = "2")
        c.conversation("unfiled")

        val vm = screens.open(ChatListViewModel(c))
        val all = vm.await { it.loaded && it.rows.size == 3 }

        vm.selectTab(ChatTab.InFolder("1"))
        val work = vm.await { it.tab == ChatTab.InFolder("1") && it.rows.size == 1 }

        assertEquals(listOf("in-work"), work.rows.map { it.id }, "a folder tab holds that folder's conversations")
        assertEquals(all.folders, work.folders, "the strip itself does not change with the selection")
        assertEquals(all.archived, work.archived)

        // Folder tabs PARTITION rather than overlap, and All is the union.
        vm.selectTab(ChatTab.InFolder("2"))
        assertEquals(listOf("in-family"), vm.await { it.tab == ChatTab.InFolder("2") }.rows.map { it.id })
        vm.selectTab(ChatTab.All)
        assertEquals(3, vm.await { it.tab == ChatTab.All && it.rows.size == 3 }.rows.size)
    }

    /**
     * Unread is derived and stored nowhere — `unread > 0`, a column the chat list already
     * computes — and a muted conversation with unread messages still appears under it, because
     * muting governs alerting and nothing else.
     */
    @Test
    fun `Unread is the unread count and a muted conversation is still in it`() = runTest {
        val c = signedIn()
        c.conversation("unread-plain", unread = 3)
        c.conversation("unread-muted", unread = 2)
        c.participant("unread-muted", mutedUntil = FAR_FUTURE_MS)
        c.conversation("read")

        val vm = screens.open(ChatListViewModel(c))
        vm.await { it.loaded && it.rows.size == 3 }
        vm.selectTab(ChatTab.Unread)

        assertEquals(
            setOf("unread-plain", "unread-muted"),
            vm.await { it.tab == ChatTab.Unread && it.rows.size == 2 }.rows.map { it.id }.toSet(),
            "mute affects the badge and the notification, never membership of Unread",
        )
    }

    @Test
    fun `the archived row counts the unread chats behind it and is recomputed`() = runTest {
        val c = signedIn()
        c.conversation("arc-1", archivedAt = 9_000, lastMessageAt = 1_000, unread = 4)
        c.conversation("arc-2", archivedAt = 9_000, lastMessageAt = 2_000, unread = 3)
        c.conversation("active", unread = 5)

        val vm = screens.open(ChatListViewModel(c))
        val ui = vm.await { it.loaded && it.archived.any }

        assertEquals(2, ui.archived.unreadChats, "two chats behind the row have unread; the active one is not counted")
        assertEquals(listOf("active"), ui.rows.map { it.id }, "an archived conversation appears in NO tab")

        // Behind the row: one flat list across every folder.
        vm.selectTab(ChatTab.Archived)
        val archived = vm.await { it.tab == ChatTab.Archived && it.rows.size == 2 }
        assertEquals(7L, archived.rows.sumOf { it.unread })

        // Derived, not stored: read one and the row's number follows with no write of its own.
        c.setUnread("arc-1", 0)
        vm.selectTab(ChatTab.All)
        assertEquals(1, vm.await { it.tab == ChatTab.All && it.archived.unreadChats == 1 }.archived.unreadChats)
    }

    @Test
    fun `folder Create is disabled offline and enqueues nothing`() = runTest {
        val c = signedIn()
        c.platform().setNetworkStatus(NetworkStatus.Offline)
        val vm = screens.open(ChatListViewModel(c))

        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.folderSheet.value.online) delay(POLL_MS) }
        }
        assertFalse(vm.folderSheet.value.online, "Create is disabled while there is no validated connection")

        vm.createFolder("Work")
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.folderSheet.value.error == null) delay(POLL_MS) }
        }

        assertEquals(0L, c.write.write { c.db.outboxQueries.queuedCount().executeAsOne() }, "management is never queued")
        assertEquals(
            0,
            c.write.write { c.db.folderQueries.foldersInOrder().executeAsList() }.size,
            "and nothing is applied optimistically to the local strip",
        )
        assertEquals(ChatTab.All, vm.await { it.loaded }.tab)
    }

    /**
     * The delete confirmation's locally counted "N conversations are filed here".
     *
     * There is no round trip for it and no `RESTRICT` behind it: the device holds every
     * conversation it participates in, so the count is a read over rows already in the store.
     * An archived conversation filed there is counted, because it is filed too — it just
     * appears in no tab, which is exactly why a count that skipped it would understate what
     * the deletion unfiles.
     */
    @Test
    fun `the delete confirmation counts filed conversations locally, archived ones included`() = runTest {
        val c = signedIn()
        c.folder("1", "Work")
        c.conversation("w1", folderId = "1")
        c.conversation("w2", folderId = "1")
        c.conversation("w3", folderId = "1", archivedAt = 9_000, lastMessageAt = 1_000)
        c.conversation("elsewhere")

        val vm = screens.open(ChatListViewModel(c))

        assertEquals(3L, vm.conversationsIn("1"), "two active and one archived are all filed there")
        assertEquals(0L, vm.conversationsIn("99"), "a folder holding nothing counts nothing")
    }

    /**
     * Both are desired end states, applied optimistically, and a no-op is silence.
     *
     * Archiving moves the conversation out of every tab in the same frame — before any network
     * write — and the queued op carries the state that was asked for rather than a toggle,
     * because a replayed toggle inverts a state the first attempt already changed.
     *
     * The repeat is the second half: filing a conversation into the folder it is already in
     * writes nothing at all, so a redundant gesture cannot clobber an in-flight row carrying a
     * different value with an identical one.
     */
    @Test
    fun `archive and file are optimistic desired states and a repeat writes nothing`() = runTest {
        val c = signedIn()
        c.folder("1", "Work")
        c.conversation("c1", lastMessageAt = 1_000)

        val vm = screens.open(ChatListViewModel(c))
        vm.await { it.loaded && it.rows.size == 1 }

        vm.setArchived("c1", true)
        assertEquals(emptyList(), vm.await { it.rows.isEmpty() }.rows.map { it.id }, "gone from All in the same frame")
        vm.selectTab(ChatTab.Archived)
        assertEquals(listOf("c1"), vm.await { it.tab == ChatTab.Archived && it.rows.size == 1 }.rows.map { it.id })

        vm.setFolder("c1", "1")
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (c.op("c1", "conv.set_folder") == null) delay(POLL_MS)
            }
        }
        val filed = requireNotNull(c.op("c1", "conv.set_folder"))
        assertEquals("c1", filed.client_id, "the coalescing key for a per-conversation op is the conversation id")

        // A repeat of the value already stored: refused locally, so the in-flight row keeps
        // the user's intent rather than being rewritten with an identical one.
        vm.setFolder("c1", "1")
        assertEquals(filed.payload, c.op("c1", "conv.set_folder")?.payload)
        assertEquals(filed.id, c.op("c1", "conv.set_folder")?.id, "and no row was replaced")

        val archived = requireNotNull(c.op("c1", "conv.set_archived"))
        assertTrue(
            archived.payload.contains("true"),
            "the payload names the state that was asked for, never an inversion",
        )
    }

    // --- fixtures ---------------------------------------------------------------

    private suspend fun signedIn(): AppContainer =
        AppContainer(TestPlatform()).also { it.session.save(token = "t", userId = ME, deviceId = "d1") }

    private fun AppContainer.platform(): TestPlatform = platform as TestPlatform

    private suspend fun AppContainer.folder(id: String, name: String, position: Long = 0) =
        write.write { db.folderQueries.insertFolder(id, name, position) }

    private suspend fun AppContainer.conversation(
        id: String,
        folderId: String? = null,
        archivedAt: Long? = null,
        lastMessageAt: Long? = null,
        unread: Long = 0,
    ) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "dm", title = id, avatarUrl = null, lastSeq = unread, lastRev = 0,
            lastMessageAt = lastMessageAt, preview = null, senderId = null,
            memberCount = null, minReadSeq = null, minDeliveredSeq = null,
            folderId = folderId, archivedAt = archivedAt, disappearSeconds = null,
            membersCanSend = null, membersCanEditInfo = null,
            request = 0, pending = 0,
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

    private suspend fun AppContainer.participant(cid: String, mutedUntil: Long?) = write.write {
        db.participantQueries.upsertParticipant(
            cid = cid,
            userId = ME,
            role = "member",
            joinedAt = 0,
            lastReadSeq = 0,
            lastReadAt = null,
            lastDeliveredSeq = 0,
            lastDeliveredAt = null,
        )
        db.participantQueries.setMuted(mutedUntil, cid, ME)
    }

    /**
     * Moves a conversation's unread count through the ordinary watermark arithmetic (myRead).
     */
    private suspend fun AppContainer.setUnread(cid: String, unread: Long) = write.write {
        db.conversationQueries.setLocalReadSeq(db.conversationQueries.byId(cid).executeAsOne().last_seq - unread, cid)
    }

    /** The one queue row a per-conversation op can own, by its own coalescing key. */
    private suspend fun AppContainer.op(cid: String, op: String) =
        write.write { db.outboxQueries.byClientIdAndOp(cid, op).executeAsOneOrNull() }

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
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val FAR_FUTURE_MS = 4_102_444_800_000L
    }
}
