package chat.skein.ui

import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.data.AttachmentKind
import chat.skein.data.SyncKeys
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StagedDraftAcrossUnlockTest {

    private val booted = mutableListOf<AppContainer>()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @AfterTest
    fun cleanup() {
        scope.cancel()
        booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `a voice draft kept by a relock keeps its file through the unlock, and sends it`() = runTest {
        val platform = TestPlatform()
        val c = unlockedAtImmediately(platform)
        val media = ComposerMedia(c, scope, CID, parent = { null }, isRequest = { false })
        media.startRecording()
        await(media) { it is MediaCompose.Recording }

        c.onBackgrounded()
        val draft = await(media) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(AttachmentKind.VOICE, draft.staged.kind)
        assertEquals(LockState.Locked, c.lockState.value, "seed check: Immediately relocked")

        c.onForegrounded()
        unlockAndAwaitSpine(c, platform)

        assertTrue(File(draft.staged.path).exists(), "the kept note's file survives the unlock")
        media.sendDraft()
        val claimed = withContext(Dispatchers.Default) {
            withTimeout(WAIT_MS) {
                var paths = emptyList<String>()
                while (draft.staged.path !in paths) {
                    delay(POLL_MS)
                    paths = c.write.write { c.db.attachmentQueries.claimedPaths().executeAsList().mapNotNull { it.local_path } }
                }
                paths
            }
        }
        assertEquals(listOf(draft.staged.path), claimed, "one queued note")
        assertTrue(File(draft.staged.path).exists(), "and the file it queued is there to upload")
    }

    @Test
    fun `a three-item preview keeps every file and thumbnail through a relock and the unlock`() = runTest {
        val platform = TestPlatform()
        val c = unlockedAtImmediately(platform)
        var n = 0
        platform.media.nextPickBatch = { (1..3).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ -> picked(platform, "pick-${++n}.jpg") }
        val media = ComposerMedia(c, scope, CID, parent = { null }, isRequest = { false })
        media.attachVisuals()
        val draft = await(media) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(3, draft.items.size)

        c.onBackgrounded()
        c.onForegrounded()
        unlockAndAwaitSpine(c, platform)

        draft.items.forEach { item ->
            assertTrue(File(item.staged.path).exists(), "${item.staged.path} survives")
            assertTrue(File(item.staged.path + ".t").exists(), "and its thumbnail")
        }
    }

    @Test
    fun `an outbox file no composer holds is still deleted by the process's first spine`() = runTest {
        val platform = TestPlatform()
        val orphan = platform.media.stage("killed-before-commit", ByteArray(8))

        unlockedAtImmediately(platform)

        assertFalse(File(orphan).exists(), "the boot sweep still collects an orphan")
    }

    /**
     * Part two, defence in depth: a sweep that does run while a composer holds a draft skips
     * it.
     */
    @Test
    fun `a sweep skips the files a live composer holds`() = runTest {
        val platform = TestPlatform()
        val c = unlockedAtImmediately(platform)
        val media = ComposerMedia(c, scope, CID, parent = { null }, isRequest = { false })
        media.startRecording()
        await(media) { it is MediaCompose.Recording }
        media.stopRecording()
        val draft = await(media) { it is MediaCompose.Draft } as MediaCompose.Draft
        val orphan = platform.media.stage("orphan-now", ByteArray(8))

        c.attachments.sweepStagedFiles()

        assertTrue(File(draft.staged.path).exists(), "a held draft is not garbage")
        assertFalse(File(orphan).exists(), "an orphan still is")
    }

    private suspend fun unlockedAtImmediately(platform: TestPlatform): AppContainer {
        val c = AppContainer(platform).also { booted += it }
        c.session.save(token = "t", userId = "me", deviceId = "d1")
        c.appLock.set(PIN)
        c.appLock.setRelockTimeout(null)
        c.chatListOrGate()
        unlockAndAwaitSpine(c, platform)
        return c
    }

    /**
     * One real unlock, awaited by the spine's last write: the sync's stamp (AppLockSpineTest's
     * way).
     */
    private suspend fun unlockAndAwaitSpine(c: AppContainer, platform: TestPlatform) {
        platform.clock.advanceBy(ROUND_MS)
        val stamp = platform.clock.nowMillis().toString()
        c.unlock(PIN)
        withContext(Dispatchers.Default) {
            withTimeout(WAIT_MS) {
                c.lockState.first { it == LockState.Real }
                while (c.session.get(SyncKeys.LAST_SYNC_AT) != stamp) delay(POLL_MS)
            }
        }
    }

    private fun picked(platform: TestPlatform, name: String): PickedMedia {
        val path = platform.media.stage(name, ByteArray(2_048))
        platform.media.stage("$name.t", ByteArray(64))
        return PickedMedia(path = path, mime = "image/jpeg", size = 2_048, width = 400, height = 300)
    }

    private suspend fun await(media: ComposerMedia, predicate: (MediaCompose) -> Boolean): MediaCompose = withContext(Dispatchers.Default) {
        withTimeout(WAIT_MS) { while (!predicate(media.media.value)) delay(POLL_MS) }
        media.media.value
    }

    private companion object {
        const val CID = "conv1"
        const val PIN = "111111"
        const val ROUND_MS = 60_000L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
