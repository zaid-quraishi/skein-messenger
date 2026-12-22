package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.data.AttachmentKind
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

class CaptureStagingTest {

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
        val c = AppContainer(platform).also { it.appScope.cancel() }
        return c to platform
    }

    private fun outbox(platform: TestPlatform): List<String> = File(platform.media.outboxDir()).listFiles()?.map { it.name }.orEmpty()

    @Test
    fun `a captured photo stages as an image, opens the preview, and its temporary file is gone`() = runTest {
        val (c, platform) = signedIn()
        var written: String? = null
        platform.media.nextCapture = { path, video ->
            assertEquals(false, video)
            written = path
            File(path).writeBytes(ByteArray(4_096))
            true
        }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.capturePhoto()

        val draft = awaitState(vm) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(AttachmentKind.IMAGE, draft.staged.kind)
        val capture = requireNotNull(written)
        assertTrue(File(capture).name.startsWith("capture-"), capture)
        assertTrue(!File(capture).exists(), "the camera's own file is deleted once staged")
        assertTrue(File(draft.staged.path).exists(), "the staged copy stays for the send")
    }

    @Test
    fun `a denied camera permission launches nothing and says so`() = runTest {
        val (c, platform) = signedIn()
        platform.media.cameraAllowed = false
        platform.media.nextCapture = { _, _ -> error("the camera was launched") }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.capturePhoto()

        awaitNotice(vm, InsertNoticeReason.CameraOff)
        assertEquals(0, platform.media.captures)
        assertEquals(MediaCompose.Idle, vm.media.value)
    }

    @Test
    fun `a cancelled capture leaves no file in the outbox`() = runTest {
        val (c, platform) = signedIn()
        platform.media.nextCapture = { path, _ ->
            File(path).writeBytes(ByteArray(10)) // a camera may leave a partial file behind
            false
        }
        val vm = screens.open(ConversationViewModel(c, CID))

        vm.captureVideo()

        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (platform.media.captures == 0) delay(POLL_MS) } }
        awaitState(vm) { it == MediaCompose.Idle }
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (outbox(platform).isNotEmpty()) delay(POLL_MS) } }
        assertEquals(emptyList(), outbox(platform))
    }

    private suspend fun awaitState(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
            vm.media.value
        }

    private suspend fun awaitNotice(vm: ConversationViewModel, reason: InsertNoticeReason) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.notice.value != reason) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
