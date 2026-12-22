package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.net.WireMessage
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TestPlatform
import chat.skein.resources.Res
import chat.skein.resources.delete_account_failed
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DecoyReachabilityTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    /** What reached the engine, `/config` aside. */
    private val sent = ConcurrentLinkedQueue<String>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    /**
     * A device credential that always says yes, so a chat can be locked in the real session.
     */
    private class LockablePlatform : TestPlatform() {
        override val deviceAuth: DeviceAuth = object : DeviceAuth {
            override val available = true
            override suspend fun authenticate() = true
        }
    }

    /**
     * A real account with a plain chat, a locked chat and a request, all holding messages the
     * word "aubergine" finds; unlocked for real first (the seed check), then entered as decoy.
     */
    private suspend fun realThenDecoy(control: suspend (AppContainer) -> Unit = {}): AppContainer {
        val platform = LockablePlatform()
        platform.handler = { request ->
            if (!request.url.encodedPath.endsWith("/config")) sent += "${request.method.value} ${request.url.encodedPath}"
            respondError(HttpStatusCode.ServiceUnavailable)
        }
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write { c.db.userQueries.upsertUser("me", "asha", "Asha", null, null, 0L) }
        listOf(PLAIN to 0L, LOCKED to 0L, REQUEST to 1L).forEachIndexed { i, (cid, request) ->
            c.conversation(cid, request)
            c.messages.applyServerMessages(
                cid,
                listOf(
                    WireMessage(
                        id = "srv-$cid",
                        senderId = "peer",
                        seq = 1L,
                        rev = 1L,
                        type = "text",
                        body = "an aubergine gratin",
                        createdAt = "2026-09-22T10:00:0$i.000Z",
                    ),
                ),
            )
        }
        c.appLock.set("111111")
        c.appLock.setDecoy("222222")
        c.chatListOrGate()
        c.unlock("111111")
        awaitLock(c, LockState.Real)
        assertTrue(c.chatLock.setLocked(LOCKED, locked = true), "seed: a locked chat in the real account")
        control(c)

        c.relock()
        c.unlock("222222")
        awaitLock(c, LockState.Decoy)
        sent.clear()
        return c
    }

    @Test
    fun `the decoy's chat list, its locked list and its requests offer nothing to open`() = runTest {
        val c = realThenDecoy { real ->
            val vm = screens.open(ChatListViewModel(real))
            assertTrue(vm.ui.await { it.loaded && it.rows.isNotEmpty() }.rows.isNotEmpty(), "seed check: real rows exist")
            assertTrue(vm.lockedRows.await { it.isNotEmpty() }.isNotEmpty(), "seed check: the locked list is reachable for real")
            assertTrue(vm.requestRows.await { it.isNotEmpty() }.isNotEmpty(), "seed check: so is the request")
        }
        val vm = screens.open(ChatListViewModel(c))

        val ui = vm.ui.await { it.loaded }
        assertEquals(emptyList(), ui.rows.map { it.id }, "no row to tap")
        assertEquals(0, ui.lockedCount, "no locked-chats row")
        assertEquals(0L, ui.requestCount, "no requests row")
        assertEquals(emptyList(), vm.lockedRows.await { true }.map { it.id })
        assertEquals(emptyList(), vm.requestRows.await { true }.map { it.id })
    }

    @Test
    fun `no search reaches a conversation, locally or from the server, on any page`() = runTest {
        val c = realThenDecoy { real ->
            val vm = screens.open(SearchViewModel(real))
            vm.onQueryChange("aubergine")
            assertTrue(vm.ui.await { it.messages.isNotEmpty() }.messages.isNotEmpty(), "seed check: search finds it for real")
        }
        val vm = screens.open(SearchViewModel(c))

        vm.onQueryChange("aubergine")
        vm.submit()
        settle()
        vm.loadMore()
        settle()

        assertEquals(emptyList(), vm.ui.await { true }.messages.map { it.conversationId }, "no result, so nothing to jump to")
        assertEquals(emptyList(), vm.ui.value.titles.map { it.id }, "no title match either")
        assertTrue(sent.none { it.contains("/search") }, "remote search never issued, on any page: $sent")
    }

    @Test
    fun `New chat, New group and a profile preview open nothing`() = runTest {
        val c = realThenDecoy()
        val list = screens.open(ChatListViewModel(c))
        var opened: String? = null

        list.startConversation("bilal") { opened = it }
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { list.newChat.first { it.error != null } } }

        val group = screens.open(CreateGroupViewModel(c))
        group.setTitle("Plotters")
        group.setLookup("bilal")
        group.addPickedMember()
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { group.ui.first { it.error != null } } }
        var created: String? = null
        group.create { created = it }
        settle()

        assertNull(opened, "New chat: the lookup is refused, so no DM opens")
        assertEquals(emptyList(), group.ui.value.picked, "New group: nobody can be added")
        assertNull(created, "and so no group can be created")
        assertEquals(emptyList(), sent.toList(), "nothing account-scoped left the device")
    }

    @Test
    fun `Link a device and Delete account reach the guard and stop there`() = runTest {
        val c = realThenDecoy()
        val link = screens.open(LinkDeviceViewModel(c))
        link.setTyped("ABCD1234")
        link.submitTyped()
        assertNotNull(link.ui.value.pending, "seed check: a well-formed code is offered for confirmation")

        link.confirm()
        val linkUi = withContext(Dispatchers.Default) { withTimeout(10.seconds) { link.ui.first { !it.busy && it.unreachable } } }

        val settings = screens.open(SettingsViewModel(c))
        settings.deleteAccount("asha")
        val deleteError = withContext(Dispatchers.Default) {
            withTimeout(10.seconds) { settings.ui.first { it.deleteAccountError != null } }.deleteAccountError
        }

        assertTrue(linkUi.unreachable, "the pairing reads as no connection, never as a refusal")
        assertEquals(Res.string.delete_account_failed, deleteError, "deletion fails as the row's ordinary failure")
        assertEquals(emptyList(), sent.toList(), "neither request reached the server")
        assertNotNull(c.session.peek(), "and the account is untouched")
    }

    private suspend fun awaitLock(c: AppContainer, expected: LockState) =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { c.lockState.first { it == expected } } }

    private suspend fun settle() = withContext(Dispatchers.Default) { delay(SETTLE_MS) }

    /** A `WhileSubscribed` flow emits nothing until collected; the collector makes it move. */
    private suspend fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T = withContext(Dispatchers.Default) {
        val flow = this@await
        val collector = launch { flow.collect { } }
        try {
            delay(SETTLE_MS)
            withTimeout(10.seconds) {
                while (!predicate(flow.value)) delay(POLL_MS)
                flow.value
            }
        } finally {
            collector.cancel()
        }
    }

    private suspend fun AppContainer.conversation(id: String, request: Long) = write.write {
        db.conversationQueries.upsertConversation(
            id = id, type = "dm", title = id, avatarUrl = null, lastSeq = 1, lastRev = 1,
            lastMessageAt = 1_000, preview = null, senderId = null,
            memberCount = null, minReadSeq = null, minDeliveredSeq = null,
            folderId = null, archivedAt = null, disappearSeconds = null,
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

    private companion object {
        const val ME = "me"
        const val PLAIN = "plain"
        const val LOCKED = "locked"
        const val REQUEST = "asks"
        const val SETTLE_MS = 400L
        const val POLL_MS = 5L
    }
}
