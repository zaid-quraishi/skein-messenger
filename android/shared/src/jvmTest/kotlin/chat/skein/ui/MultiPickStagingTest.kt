package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.media.InsertSource
import chat.skein.media.MediaCaps
import chat.skein.media.SniffedFormat
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
class MultiPickStagingTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    private fun signedIn(): Pair<AppContainer, TestPlatform> {
        val platform = TestPlatform()
        return AppContainer(platform).also { it.appScope.cancel() } to platform
    }

    private fun picked(bytes: Int): PickedMedia {
        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(bytes)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300)
    }

    @Test
    fun `five picked with one too large give a four-item draft and say one was left out`() = runTest {
        val (c, platform) = signedIn()
        platform.media.nextPickBatch = { (1..5).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { handle, _ ->
            picked(if (handle.uri.endsWith("/3")) (MediaCaps.IMAGE_BYTES + 1).toInt() else 2_048)
        }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.attachVisuals()

        val draft = awaitState(vm) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(4, draft.items.size)
        assertEquals(InsertNoticeReason.TooLarge, vm.composerMedia.notice.value)
        assertEquals(
            chat.skein.media.StagingResult.TooLarge(chat.skein.data.AttachmentKind.IMAGE, MediaCaps.IMAGE_BYTES, MediaCaps.IMAGE_BYTES + 1),
            vm.composerMedia.noticeDetail.value,
        )
    }

    @Test
    fun `a picker that hands back 35 stages 30 and says 5 were left out`() = runTest {
        val (c, platform) = signedIn()
        var staged = 0
        platform.media.nextPickBatch = { (1..35).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ ->
            staged++
            picked(1_024)
        }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.attachVisuals()

        val draft = awaitState(vm) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(30, draft.items.size)
        assertEquals(30, staged, "the five past the limit are never read")
        assertEquals(InsertNoticeReason.OverLimit, vm.composerMedia.notice.value)
        assertEquals(5, vm.composerMedia.noticeCount.value)
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Test
    fun `an item pasted onto a draft of 30 is said to be past the limit`() = runTest {
        val (c, platform) = signedIn()
        platform.media.nextPickBatch = { (1..30).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ -> picked(1_024) }
        val gif = picked(1_024)
        platform.media.nextStageInserted = {
            chat.skein.platform.Inserted(
                gif.copy(mime = "image/gif", animated = true),
                chat.skein.media.SniffedFormat.GIF,
                transparent = false,
            )
        }
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.attachVisuals()
        awaitState(vm) { (it as? MediaCompose.Draft)?.items?.size == 30 }

        vm.composerMedia.onInserted(
            chat.skein.platform.InsertedItem("content://gif", "image/gif", chat.skein.media.InsertSource.CLIPBOARD, content = null),
        )

        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.notice.value == null) delay(POLL_MS) } }
        assertEquals(30, (vm.media.value as MediaCompose.Draft).items.size)
        assertEquals(InsertNoticeReason.OverLimit, vm.composerMedia.notice.value)
        assertEquals(1, vm.composerMedia.noticeCount.value)
    }

    @Test
    fun `the staging counts 1 of 4 through 4 of 4`() = runTest {
        val (c, platform) = signedIn()
        val seen = mutableListOf<MediaCompose>()
        lateinit var vm: ConversationViewModel
        platform.media.nextPickBatch = { (1..4).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ ->
            seen += vm.media.value
            picked(1_024)
        }
        vm = screens.open(ConversationViewModel(c, CID))

        vm.attachVisuals()

        awaitState(vm) { it is MediaCompose.Draft }
        assertEquals<List<MediaCompose>>((1..4).map { MediaCompose.Staging(it, 4) }, seen)
    }

    @Test
    fun `the staging row reads Preparing 2 of 4`() = runComposeUiTest {
        setContent { Themed { StagingRow(MediaCompose.Staging(2, 4)) } }
        onNodeWithText("Preparing 2 of 4…").assertExists()
    }

    private fun gif(): Inserted {
        val file = File.createTempFile("gif", ".gif").also { it.writeBytes(ByteArray(1_024)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(
                path = file.absolutePath,
                mime = "image/gif",
                size = file.length(),
                width = 200,
                height = 100,
                animated = true,
            ),
            format = SniffedFormat.GIF,
            transparent = false,
        )
    }

    @Test
    fun `a keyboard GIF arriving while a pick of 20 prepares joins them`() = runTest {
        val (c, platform) = signedIn()
        val gate = CompletableDeferred<Unit>()
        val photos = mutableListOf<String>()
        platform.media.nextPickBatch = { (1..20).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { handle, _ ->
            if (handle.uri.endsWith("/8")) gate.await()
            picked(1_024).also { photos += it.path }
        }
        platform.media.nextStageInserted = { gif() }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.attachVisuals()
        awaitState(vm) { it == MediaCompose.Staging(8, 20) }
        vm.composerMedia.onInserted(InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, null))
        gate.complete(Unit)

        val draft = awaitState(vm) {
            (it as? MediaCompose.Draft)?.let { d -> !d.replacing && d.items.size == 21 } == true
        } as MediaCompose.Draft
        assertEquals(List(20) { "image/jpeg" } + "image/gif", draft.items.map { it.staged.mime }, "the 20 in order, then the GIF")
        assertTrue(photos.all { File(it).exists() }, "every photo is still staged")
    }

    @Test
    fun `a keyboard GIF arriving while the preview's plus prepares joins the draft`() = runTest {
        val (c, platform) = signedIn()
        platform.media.nextPickBatch = { (1..2).map { PickHandle("content://first/$it") } }
        platform.media.nextStagePick = { _, _ -> picked(1_024) }
        platform.media.nextStageInserted = { gif() }
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.attachVisuals()
        awaitState(vm) { (it as? MediaCompose.Draft)?.items?.size == 2 }

        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        platform.media.nextPickBatch = { (1..3).map { PickHandle("content://more/$it") } }
        platform.media.nextStagePick = { handle, _ ->
            if (handle.uri.endsWith("/2")) {
                reached.complete(Unit)
                gate.await()
            }
            picked(1_024)
        }
        vm.composerMedia.addVisuals()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { reached.await() } }
        vm.composerMedia.onInserted(InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, null))
        gate.complete(Unit)

        val draft = awaitState(vm) {
            (it as? MediaCompose.Draft)?.let { d -> !d.replacing && d.items.size == 6 } == true
        } as MediaCompose.Draft
        assertEquals("image/gif", draft.items.last().staged.mime, "the GIF joins after the five photos")
    }

    /**
     * A 2-item draft whose "+" is held on its second pick, and a keyboard GIF staged meanwhile,
     * waiting to join.
     */
    private suspend fun plusHeldWithGif(vm: ConversationViewModel, platform: TestPlatform): Pair<String, CompletableDeferred<Unit>> {
        platform.media.nextPickBatch = { (1..2).map { PickHandle("content://first/$it") } }
        platform.media.nextStagePick = { _, _ -> picked(1_024) }
        var gifPath: String? = null
        platform.media.nextStageInserted = { gif().also { gifPath = it.picked.path } }
        vm.attachVisuals()
        awaitState(vm) { (it as? MediaCompose.Draft)?.items?.size == 2 }
        val gate = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        platform.media.nextPickBatch = { (1..3).map { PickHandle("content://more/$it") } }
        platform.media.nextStagePick = { handle, _ ->
            if (handle.uri.endsWith("/2")) {
                reached.complete(Unit)
                gate.await()
            }
            picked(1_024)
        }
        vm.composerMedia.addVisuals()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { reached.await() } }
        vm.composerMedia.onInserted(InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, null))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (gifPath == null) delay(POLL_MS) } }
        return requireNotNull(gifPath) to gate
    }

    @Test
    fun `a discard during the plus's join deletes the joined GIF and stays empty`() = runTest {
        val (c, platform) = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        val (gifPath, gate) = plusHeldWithGif(vm, platform)

        vm.composerMedia.discardDraft()
        gate.complete(Unit)
        withContext(Dispatchers.Default) { delay(1_000) }
        assertEquals(MediaCompose.Idle, vm.media.value, "no preview reopens")
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (File(gifPath).exists()) delay(POLL_MS) } }
    }

    @Test
    fun `closing the chat during a join deletes the joined GIF`() = runTest {
        val (c, platform) = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        val (gifPath, gate) = plusHeldWithGif(vm, platform)

        // Closing waits for the screen's work, which the held pick is, so the pick ends first.
        Thread {
            Thread.sleep(300)
            gate.complete(Unit)
        }.start()
        screens.closeAll()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (File(gifPath).exists()) delay(POLL_MS) } }
    }

    @Test
    fun `a cancelled multi-pick deletes what it staged`() = runTest {
        val (c, platform) = signedIn()
        val gate = CompletableDeferred<Unit>()
        val written = mutableListOf<String>()
        platform.media.nextPickBatch = { (1..5).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { handle, _ ->
            val file = picked(1_024).also { written += it.path }
            if (handle.uri.endsWith("/3")) gate.await()
            file
        }
        val job = launch(Dispatchers.Default) { c.staging.stageVisuals() }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (written.size < 3) delay(POLL_MS) } }
        job.cancel()
        gate.complete(Unit)
        job.join()
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (written.any { File(it).exists() }) delay(POLL_MS) }
        }
        assertTrue(written.none { File(it).exists() }, "nothing staged survives the cancel")
    }

    private suspend fun awaitState(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
            vm.media.value
        }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
    }
}
