package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.media.InsertSource
import chat.skein.media.SniffedFormat
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
class ThreadInsertTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a keyboard GIF in a thread opens the preview and sends as a reply to the root`() = runTest {
        val c = AppContainer(TestPlatform())
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "root", serverId = "srv-root", cid = CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "text", body = "shall we say seven", createdAt = 1, localCreatedAt = 1,
                editedAt = null, deletedAt = null,
            )
        }
        c.appScope.cancel()
        val vm = screens.open(ThreadViewModel(c, CID, "root"))
        (c.platform as TestPlatform).media.nextStageInserted = { gif() }

        awaitRoot(vm)
        vm.composerMedia.onInserted(InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, content = null))
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.media.value !is MediaCompose.Draft) delay(POLL_MS) }
        }
        assertIs<MediaCompose.Draft>(vm.composerMedia.media.value, "the preview opens in the thread")

        val replies = CopyOnWriteArrayList<String>()
        // Undispatched: listening before the send, or a busy machine loses the announcement.
        val following = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) {
            vm.ownReply.collect { replies += it }
        }
        vm.composerMedia.sendDraft()
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.media.value != MediaCompose.Idle) delay(POLL_MS) }
        }
        val sent = c.write.write {
            val page = c.db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList().single { it.type == "media" }
            c.db.messageQueries.byLocalId(page.local_id).executeAsOne()
        }
        assertEquals("srv-root", sent.parent_message_id, "a media reply in the thread")
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (replies.isEmpty()) delay(POLL_MS) } }
        following.cancel()
        assertEquals(listOf(sent.local_id), replies.toList(), "the sent reply is announced, so the thread goes to it")
    }

    @Test
    fun `an announcement group's thread takes no keyboard media from a member`() = runTest {
        val c = AppContainer(TestPlatform())
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "group", title = "Notices", avatarUrl = null, lastSeq = 1, lastRev = 1,
                lastMessageAt = 1, preview = null, senderId = null, memberCount = 2, minReadSeq = null,
                minDeliveredSeq = null, folderId = null, archivedAt = null, disappearSeconds = null,
                membersCanSend = 0, membersCanEditInfo = 0, request = 0, pending = 0,
            )
            c.db.participantQueries.upsertRosterMember(CID, ME, "member", 1)
            c.db.participantQueries.upsertRosterMember(CID, "admin1", "admin", 1)
            c.db.messageQueries.upsertFromServer(
                localId = "root", serverId = "srv-root", cid = CID, senderId = "admin1", parentId = null,
                seq = 1, rev = 1, type = "text", body = "office closed friday", createdAt = 1, localCreatedAt = 1,
                editedAt = null, deletedAt = null,
            )
        }
        c.appScope.cancel()
        val vm = screens.open(ThreadViewModel(c, CID, "root"))
        (c.platform as TestPlatform).media.nextStageInserted = { sticker() }
        awaitRoot(vm)
        withContext(Dispatchers.Default) {
            kotlinx.coroutines.withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (vm.canSend.value) delay(POLL_MS) }
        }

        vm.composerMedia.onInserted(InsertedItem("content://s", "image/png", InsertSource.KEYBOARD, content = null))
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }

        assertEquals(0L, c.write.write { c.db.outboxQueries.queuedCount().executeAsOne() }, "nothing queued for the server to refuse")
        assertEquals(false, vm.canSend.value, "a member may not send here")
    }

    private fun sticker(): Inserted {
        val file = File.createTempFile("thread-sticker", ".bin").also { it.writeBytes(ByteArray(1_024)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(
                path = file.absolutePath,
                mime = "image/png",
                size = file.length(),
                width = 400,
                height = 400,
                borderless = true,
            ),
            format = SniffedFormat.PNG,
            transparent = true,
        )
    }

    /** The root's server id resolves asynchronously; a send before it would have no parent. */
    private suspend fun awaitRoot(vm: ThreadViewModel) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (!vm.hasRoot()) delay(POLL_MS) }
    }

    private fun gif(): Inserted {
        val file = File.createTempFile("thread-gif", ".bin").also { it.writeBytes(ByteArray(1_024)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(
                path = file.absolutePath,
                mime = "image/gif",
                size = file.length(),
                width = 400,
                height = 300,
                animated = true,
            ),
            format = SniffedFormat.GIF,
            transparent = false,
        )
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 500L
    }
}
