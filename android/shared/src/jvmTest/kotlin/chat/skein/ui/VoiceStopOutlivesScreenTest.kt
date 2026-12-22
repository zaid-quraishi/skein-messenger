package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class VoiceStopOutlivesScreenTest {

    private val booted = mutableListOf<AppContainer>()

    @AfterTest
    fun cleanup() = booted.forEach { it.appScope.cancel() }

    private class Rig(
        val platform: TestPlatform,
        val media: ComposerMedia,
        val scope: CoroutineScope,
        val sent: ConcurrentLinkedQueue<String>,
    )

    private suspend fun recording(): Pair<Rig, String> {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val sent = ConcurrentLinkedQueue<String>()
        val media = ComposerMedia(c, scope, CID, parent = { null }, isRequest = { false }, send = { staged, _, _, _ ->
            sent += staged.path
            "local-${sent.size}"
        })
        media.startRecording()
        until { media.media.value is MediaCompose.Recording }
        val path = (media.media.value as MediaCompose.Recording).path
        platform.media.testRecorder.stopLatch = CountDownLatch(1)
        return Rig(platform, media, scope, sent) to path
    }

    @Test
    fun `a note sent as the chat closes is still sent`() = runTest {
        val (rig, path) = recording()
        rig.media.stopRecordingAndSend()
        until { rig.platform.media.testRecorder.inStop }

        rig.scope.cancel() // the chat leaves: its ViewModel is cleared
        rig.media.close()
        rig.platform.media.testRecorder.stopLatch?.countDown()

        until { rig.sent.isNotEmpty() }
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        assertEquals(listOf(path), rig.sent.toList(), "sent once")
        assertFalse(rig.platform.media.testRecorder.active, "and the recorder is free")
    }

    @Test
    fun `a note stopped to a draft as the chat closes is deleted and not sent`() = runTest {
        val (rig, path) = recording()
        rig.media.stopRecording()
        until { rig.platform.media.testRecorder.inStop }

        rig.scope.cancel()
        rig.media.close()
        rig.platform.media.testRecorder.stopLatch?.countDown()

        until { !File(path).exists() }
        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        assertEquals(emptyList(), rig.sent.toList(), "a draft nobody can see is not sent")
    }

    private suspend fun until(what: () -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(WAIT_MS) { while (!what()) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val WAIT_MS = 5_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 200L
    }
}
