package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.call.CallState
import chat.skein.data.AttachmentKind
import chat.skein.net.SocketEvent
import chat.skein.platform.TestPlatform
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class VoiceCallInterruptTest {

    private val screens = TestScreens()
    private val booted = mutableListOf<AppContainer>()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        booted.forEach { it.appScope.cancel() }
        Dispatchers.resetMain()
    }

    private suspend fun signedIn(): AppContainer {
        val platform = TestPlatform().also { it.handler = { respondError(HttpStatusCode.InternalServerError) } }
        return AppContainer(platform).also { c ->
            booted += c
            c.session.save(token = "t", userId = "me", deviceId = "d1")
            c.chatListOrGate()
        }
    }

    @Test
    fun `a call ringing in keeps the recording as a draft`() = runTest {
        val c = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.startRecording()
        await(vm) { it is MediaCompose.Recording }
        withContext(Dispatchers.Default) {
            val controller = c.callController
            withTimeout(TIMEOUT_MS) { c.callBus.subscribers.first { it > 0 } }
            c.callBus.emit(SocketEvent.CallOffer(CID, 7L, "u9", "Asha", "sdp", kind = "voice"))
            withTimeout(TIMEOUT_MS) { controller.state.first { it is CallState.IncomingRinging } }
        }
        val draft = await(vm) { it is MediaCompose.Draft }
        assertIs<MediaCompose.Draft>(draft)
        assertEquals(AttachmentKind.VOICE, draft.staged.kind)
        assertEquals(0L, c.write.write { c.db.outboxQueries.queuedCount().executeAsOne() }, "nothing is sent")
    }

    @Test
    fun `placing a call keeps the recording as a draft`() = runTest {
        val c = signedIn()
        val vm = screens.open(ConversationViewModel(c, CID))
        vm.startRecording()
        await(vm) { it is MediaCompose.Recording }
        vm.placeCall()
        val draft = await(vm) { it is MediaCompose.Draft }
        assertEquals(AttachmentKind.VOICE, (draft as MediaCompose.Draft).staged.kind)
    }

    private suspend fun await(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
            vm.media.value
        }

    private companion object {
        const val CID = "conv1"
        const val TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
