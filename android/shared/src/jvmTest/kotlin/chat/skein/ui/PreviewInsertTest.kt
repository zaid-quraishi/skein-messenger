package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.media.InsertSource
import chat.skein.media.SniffedFormat
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
class PreviewInsertTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private fun file(name: String): File = File.createTempFile(name, ".bin").also {
        it.writeBytes(ByteArray(1_024))
        it.deleteOnExit()
    }

    private fun photo() = PickedMedia(path = file("photo").absolutePath, mime = "image/jpeg", size = 1_024, width = 400, height = 300)

    private fun gif() = Inserted(
        picked = PickedMedia(path = file("gif").absolutePath, mime = "image/gif", size = 1_024, width = 400, height = 300, animated = true),
        format = SniffedFormat.GIF,
        transparent = false,
    )

    private val keyboardGif = InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, content = null)

    private suspend fun signedIn(): AppContainer = AppContainer(TestPlatform()).also { c ->
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            c.db.messageQueries.upsertFromServer(
                localId = "root", serverId = "srv-root", cid = CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "text", body = "the plan", createdAt = 1, localCreatedAt = 1,
                editedAt = null, deletedAt = null,
            )
        }
        c.appScope.cancel()
        val media = (c.platform as TestPlatform).media
        media.nextPick = { photo() }
        media.nextStagePick = { _, _ -> photo() }
        media.nextPickBatch = { (1..2).map { PickHandle("content://pick/$it") } }
        media.nextStageInserted = { gif() }
    }

    /** Opens a draft of [items] through [controller] and hands it a keyboard GIF. */
    private suspend fun insertInto(controller: ComposerMedia, items: Int): Pair<MediaCompose.Draft, MediaCompose.Draft> {
        if (items == 1) controller.attachVisual() else controller.attachVisuals()
        val before = await(controller) { (it as? MediaCompose.Draft)?.items?.size == items } as MediaCompose.Draft
        controller.onInserted(keyboardGif)
        val after = await(controller) { d -> d is MediaCompose.Draft && d.items.any { it.staged.mime == "image/gif" } && !d.replacing }
        return before to (after as MediaCompose.Draft)
    }

    @Test
    fun `in the conversation, one item is replaced and two get the new one added`() = runTest {
        val vm = screens.open(ConversationViewModel(signedIn(), CID))
        val (one, replaced) = insertInto(vm.composerMedia, 1)
        assertEquals(1, replaced.items.size, "the one item is replaced")
        assertEquals("image/gif", replaced.staged.mime)
        awaitGone(one.staged.path)

        vm.composerMedia.discardDraft()
        await(vm.composerMedia) { it == MediaCompose.Idle }
        val (two, appended) = insertInto(vm.composerMedia, 2)
        assertEquals(3, appended.items.size, "two picked on purpose keep both")
        assertEquals(two.items.map { it.staged.path }, appended.items.take(2).map { it.staged.path })
        assertEquals("image/gif", appended.items.last().staged.mime)
        assertTrue(two.items.all { File(it.staged.path).exists() }, "nothing picked is deleted")
    }

    @Test
    fun `in a thread, one item is replaced and two get the new one added`() = runTest {
        val vm = screens.open(ThreadViewModel(signedIn(), CID, "root"))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (!vm.hasRoot()) delay(POLL_MS) } }
        val (_, replaced) = insertInto(vm.composerMedia, 1)
        assertEquals(1, replaced.items.size)

        vm.composerMedia.discardDraft()
        await(vm.composerMedia) { it == MediaCompose.Idle }
        val (_, appended) = insertInto(vm.composerMedia, 2)
        assertEquals(3, appended.items.size)
    }

    private suspend fun await(controller: ComposerMedia, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(controller.media.value)) delay(POLL_MS) }
            controller.media.value
        }

    private suspend fun awaitGone(path: String) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (File(path).exists()) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
