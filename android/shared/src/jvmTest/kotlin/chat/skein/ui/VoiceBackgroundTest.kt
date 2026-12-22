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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceBackgroundTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `going to the background while recording keeps a draft and sends nothing`() = runTest {
        val c = AppContainer(TestPlatform()).also { c ->
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.appScope.cancel()
        }
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.startRecording()
        awaitState(vm) { it is MediaCompose.Recording }

        c.onBackgrounded()

        val draft = awaitState(vm) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(AttachmentKind.VOICE, draft.staged.kind)
        assertEquals(0L, c.write.write { c.db.outboxQueries.queuedCount().executeAsOne() }, "nothing is sent")
    }

    private suspend fun awaitState(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
            vm.media.value
        }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
