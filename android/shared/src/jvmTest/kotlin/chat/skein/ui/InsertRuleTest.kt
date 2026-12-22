package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.media.InsertSource
import chat.skein.media.SniffedFormat
import chat.skein.net.SendPayload
import chat.skein.net.SkeinJson
import chat.skein.platform.Inserted
import chat.skein.platform.InsertedItem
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
class InsertRuleTest {

    private val screens = TestScreens()
    private val stagedCount = AtomicInteger()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `a new item replaces an open draft, keeps its caption, and the first staged file is gone`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val photo = draftOf(c, vm, staged(mime = "image/jpeg"))
        vm.composerMedia.caption.setTextAndPlaceCursorAtEnd("look")

        c.stageNext(staged(animated = true, mime = "image/gif"))
        vm.onInserted(item("gif", InsertSource.KEYBOARD))

        val replaced = awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.mime == "image/gif" } as MediaCompose.Draft
        assertTrue(replaced.staged.animated)
        assertEquals("look", vm.composerMedia.caption.text.toString(), "the caption survives a replacement")
        // The new draft shows first, then the old file goes (a replacement arriving meanwhile
        // must keep the new draft, not the file being deleted); wait for it, bounded.
        withContext(Dispatchers.Default) { withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (File(photo.path).exists()) delay(POLL_MS) } }
        assertFalse(File(photo.path).exists(), "the photo's staged file is discarded")
        assertEquals(0L, c.outboxCount(), "nothing is sent")
    }

    @Test
    fun `a frameless keyboard sticker replacing a draft opens the preview and sends no caption`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        draftOf(c, vm, staged(mime = "image/jpeg"))
        vm.composerMedia.caption.setTextAndPlaceCursorAtEnd("look")

        c.stageNext(staged(borderless = true))
        vm.onInserted(item("sticker", InsertSource.KEYBOARD))

        awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.borderless == true }
        assertEquals(0L, c.outboxCount(), "a replacement always opens the preview, even a sticker")

        vm.sendDraft()
        awaitState(vm) { it == MediaCompose.Idle }
        assertNull(c.sentMediaPayload().body, "a frameless item never carries the old caption")
        assertEquals("", vm.composerMedia.caption.text.toString(), "the field is cleared after a send")
    }

    @Test
    fun `an insert still staging is cancelled, the new item wins and the partial is gone`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val first = staged(mime = "image/png")
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val second = staged(animated = true, mime = "image/gif")
        c.platform().media.nextStageInserted = { item ->
            stagedCount.incrementAndGet()
            if (item.uri == "content://first") {
                started.complete(Unit)
                gate.await()
                first
            } else {
                second
            }
        }

        vm.onInserted(item("first", InsertSource.CLIPBOARD))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { started.await() } }
        vm.onInserted(item("second", InsertSource.KEYBOARD))
        awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.mime == "image/gif" }
        gate.complete(Unit)

        // The cancelled copy finishes its IO, then deletes what it wrote; wait for that,
        // bounded.
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (File(first.picked.path).exists()) delay(POLL_MS) }
            delay(SETTLE_MS)
        }
        val shown = assertIs<MediaCompose.Draft>(vm.media.value)
        assertEquals(second.picked.path, shown.staged.path, "the new item wins")
        assertFalse(File(first.picked.path).exists(), "the cancelled staging's file is deleted")
    }

    @Test
    fun `a send in flight is not cancelled - the item is dropped with Busy, the send completes, and Busy clears`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        draftOf(c, vm, staged(mime = "image/jpeg"))
        // Park the single writer thread, so the send's outbox write waits and the send is in
        // flight.
        val writer = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val hold = c.appScopeFreeLaunch { c.write.write { parked.countDown().also { writer.await() } } }
        parked.await()

        try {
            vm.sendDraft()
            assertEquals(MediaCompose.Staging, vm.media.value)
            c.stageNext(staged(animated = true, mime = "image/gif"))
            vm.onInserted(item("gif", InsertSource.KEYBOARD))

            assertEquals(InsertNoticeReason.Busy, vm.composerMedia.notice.value)
            assertEquals(MediaCompose.Staging, vm.media.value, "the send is not cancelled")
        } finally {
            // Always un-park the writer: a failed assertion must not leave the send (and
            // `TestScreens.closeAll`, which joins it) waiting forever.
            writer.countDown()
        }
        hold.join()
        awaitState(vm) { it == MediaCompose.Idle }
        assertEquals(2L, c.outboxCount(), "the photo's send completed (att.upload + msg.send)")
        assertEquals(0, stagedCount.get(), "the dropped GIF was never staged (draftOf zeroes the count after the photo)")
        assertNull(vm.composerMedia.notice.value, "Busy clears when the send it waited on completes")
    }

    @Test
    fun `two quick keyboard stickers both send`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        c.platform().media.nextStageInserted = { item ->
            if (item.uri == "content://a") {
                started.complete(Unit)
                gate.await()
            }
            staged(borderless = true)
        }

        vm.onInserted(item("a", InsertSource.KEYBOARD))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { started.await() } }
        vm.onInserted(item("b", InsertSource.KEYBOARD))
        gate.complete(Unit)

        withContext(Dispatchers.Default) { withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (c.outboxCount() < 4L) delay(POLL_MS) } }
        assertEquals(4L, c.outboxCount(), "two stickers: two att.upload and two msg.send")
        awaitState(vm) { it == MediaCompose.Idle }
        assertNull(vm.composerMedia.notice.value, "and nothing was refused")
    }

    @Test
    fun `a picker staging replaced by a keyboard sticker opens the preview`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        c.platform().media.nextStageInserted = { item ->
            if (item.uri == "content://clip") {
                started.complete(Unit)
                gate.await()
                staged(mime = "image/jpeg")
            } else {
                staged(borderless = true)
            }
        }

        vm.onInserted(item("clip", InsertSource.CLIPBOARD))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { started.await() } }
        vm.onInserted(item("sticker", InsertSource.KEYBOARD))
        gate.complete(Unit)

        val stickerShown = { (vm.media.value as? MediaCompose.Draft)?.staged?.borderless == true }
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (!stickerShown()) delay(POLL_MS) }
            delay(SETTLE_MS)
        }
        assertEquals(0L, c.outboxCount(), "a replacement always opens the preview, so nothing is sent")
        assertTrue((vm.media.value as? MediaCompose.Draft)?.staged?.borderless == true, "the sticker is in the preview: ${vm.media.value}")
    }

    @Test
    fun `a replacement keeps the draft on screen while the new item stages`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        draftOf(c, vm, staged(mime = "image/jpeg"))
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        c.platform().media.nextStageInserted = {
            started.complete(Unit)
            gate.await()
            staged(animated = true, mime = "image/gif")
        }
        val seen = java.util.concurrent.ConcurrentLinkedQueue<MediaCompose>()
        val collector = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { vm.media.collect { seen += it } }

        try {
            vm.onInserted(item("gif", InsertSource.KEYBOARD))
            withContext(Dispatchers.Default) {
                withTimeout(AWAIT_TIMEOUT_MS) { started.await() }
                delay(SETTLE_MS)
            }
            gate.complete(Unit)
            awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.mime == "image/gif" }
        } finally {
            gate.complete(Unit)
            collector.cancel()
        }
        assertFalse(seen.any { it is MediaCompose.Staging }, "no Staging between the two drafts: $seen")
    }

    @Test
    fun `a replacement that cannot be staged keeps the photo`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        val photo = draftOf(c, vm, staged(mime = "image/jpeg"))

        // Too large: one byte over the image cap.
        c.stageNext(staged(mime = "image/gif", bytes = chat.skein.media.MediaCaps.IMAGE_BYTES.toInt() + 1))
        vm.onInserted(item("huge", InsertSource.KEYBOARD))
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(AWAIT_TIMEOUT_MS) {
                while (vm.composerMedia.notice.value == null && vm.media.value !is MediaCompose.Rejected) delay(POLL_MS)
            }
        }
        assertEquals(photo.path, (vm.media.value as? MediaCompose.Draft)?.staged?.path, "too large: the photo stays: ${vm.media.value}")
        assertTrue(File(photo.path).exists(), "and its file is kept")

        // Unreadable: the stager answers nothing.
        vm.dismissMediaNotice()
        c.platform().media.nextStageInserted = { null }
        vm.onInserted(item("broken", InsertSource.KEYBOARD))
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.notice.value == null) delay(POLL_MS) }
        }
        assertEquals(photo.path, (vm.media.value as? MediaCompose.Draft)?.staged?.path, "unreadable: the photo stays")
        assertTrue(File(photo.path).exists())
    }

    @Test
    fun `recording drops the item with FinishRecording and the recording goes on`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        vm.startRecording()
        val recording = awaitState(vm) { it is MediaCompose.Recording }

        c.stageNext(staged(borderless = true))
        vm.onInserted(item("sticker", InsertSource.KEYBOARD))

        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        assertEquals(recording, vm.media.value, "the recording carries on")
        assertEquals(InsertNoticeReason.FinishRecording, vm.composerMedia.notice.value)
        assertEquals(0, stagedCount.get(), "nothing is staged")
    }

    @Test
    fun `editing drops the item with NotInEdit`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        vm.beginEdit(c.seedOwn("mine"))

        c.stageNext(staged(animated = true, mime = "image/gif"))
        vm.onInserted(item("gif", InsertSource.KEYBOARD))

        withContext(Dispatchers.Default) { delay(SETTLE_MS) }
        assertEquals(MediaCompose.Idle, vm.media.value)
        assertEquals(InsertNoticeReason.NotInEdit, vm.composerMedia.notice.value)
        assertEquals(0, stagedCount.get())
        assertEquals(0L, c.outboxCount())
    }

    @Test
    fun `an unanswered request previews a keyboard sticker, and Send is the acceptance`() = runTest {
        val c = signedIn(request = true)
        val vm = conversation(c)
        awaitRequestState(vm)

        c.stageNext(staged(borderless = true))
        vm.onInserted(item("sticker", InsertSource.KEYBOARD))

        awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.borderless == true }
        assertEquals(0L, c.outboxCount(), "nothing is sent until the user presses Send")

        vm.sendDraft()
        awaitState(vm) { it == MediaCompose.Idle }
        assertEquals(2L, c.outboxCount(), "pressing Send sends it")
    }

    @Test
    fun `idle is unchanged - a keyboard sticker sends at once and a GIF opens the preview`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        c.stageNext(staged(borderless = true))
        vm.onInserted(item("sticker", InsertSource.KEYBOARD))
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (c.outboxCount() < 2L) delay(POLL_MS) } }
        awaitState(vm) { it == MediaCompose.Idle }

        c.stageNext(staged(animated = true, mime = "image/gif"))
        vm.onInserted(item("gif", InsertSource.KEYBOARD))
        awaitState(vm) { it is MediaCompose.Draft }
        assertNull(vm.composerMedia.notice.value)
    }

    // --- fixtures ----------------------------------------------------------------

    @Test
    fun `a pending voice draft is not replaced by an insert`() = runTest {
        for (background in listOf(false, true)) {
            for (source in listOf(InsertSource.KEYBOARD, InsertSource.CLIPBOARD)) {
                val c = signedIn()
                val vm = conversation(c)
                vm.startRecording()
                awaitState(vm) { it is MediaCompose.Recording }
                if (background) c.onBackgrounded() else vm.composerMedia.stopRecording()
                val voice = awaitState(vm) { (it as? MediaCompose.Draft)?.staged?.kind == chat.skein.data.AttachmentKind.VOICE }
                val voicePath = (voice as MediaCompose.Draft).staged.path
                stagedCount.set(0)
                c.stageNext(staged(animated = true, mime = "image/gif"))
                vm.onInserted(item("gif", source))
                withContext(Dispatchers.Default) { delay(SETTLE_MS) }
                assertEquals(voice, vm.media.value, "the voice draft stays ($source, background=$background)")
                assertTrue(File(voicePath).exists(), "the recording is kept")
                assertEquals(InsertNoticeReason.FinishRecording, vm.composerMedia.notice.value)
                assertEquals(0, stagedCount.get(), "nothing was staged")
                assertEquals(0L, c.outboxCount(), "nothing is sent")
            }
        }
    }

    private fun item(name: String, source: InsertSource) = InsertedItem("content://$name", "image/png", source, content = null)

    private fun staged(
        animated: Boolean = false,
        borderless: Boolean = false,
        mime: String = "image/png",
        bytes: Int = FIXTURE_BYTES,
    ): Inserted {
        val file = File.createTempFile("insert", ".bin").also { it.writeBytes(ByteArray(bytes)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(
                path = file.absolutePath,
                mime = mime,
                size = file.length(),
                width = 500,
                height = 500,
                animated = animated,
                borderless = borderless,
            ),
            format = if (mime == "image/gif") SniffedFormat.GIF else SniffedFormat.PNG,
            transparent = borderless,
        )
    }

    private fun AppContainer.stageNext(inserted: Inserted) {
        platform().media.nextStageInserted = {
            stagedCount.incrementAndGet()
            inserted
        }
    }

    /**
     * A picked-from-clipboard photo in the preview: the draft every replacement starts from.
     */
    private suspend fun draftOf(c: AppContainer, vm: ConversationViewModel, inserted: Inserted): chat.skein.data.StagedMedia {
        c.stageNext(inserted)
        vm.onInserted(item("photo", InsertSource.CLIPBOARD))
        val draft = awaitState(vm) { it is MediaCompose.Draft } as MediaCompose.Draft
        stagedCount.set(0)
        return draft.staged
    }

    private suspend fun signedIn(request: Boolean = false): AppContainer = AppContainer(TestPlatform()).also { c ->
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write {
            c.db.conversationQueries.upsertConversation(
                id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 0, lastRev = 0,
                lastMessageAt = null, preview = null, senderId = null,
                memberCount = null, minReadSeq = null, minDeliveredSeq = null,
                folderId = null, archivedAt = null, disappearSeconds = null,
                membersCanSend = null, membersCanEditInfo = null,
                request = if (request) 1 else 0, pending = 0,
            )
        }
        c.appScope.cancel()
    }

    private fun conversation(c: AppContainer): ConversationViewModel = screens.open(ConversationViewModel(c, CID))

    private fun AppContainer.platform(): TestPlatform = platform as TestPlatform

    /** Runs [block] on its own scope, since the container's app scope is cancelled here. */
    private fun AppContainer.appScopeFreeLaunch(block: suspend () -> Unit) =
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { block() }

    private suspend fun AppContainer.seedOwn(localId: String): Bubble {
        write.write {
            db.messageQueries.upsertFromServer(
                localId = localId, serverId = localId, cid = CID, senderId = ME, parentId = null,
                seq = 1, rev = 1, type = "text", body = "mine", createdAt = 1, localCreatedAt = 1,
                editedAt = null, deletedAt = null,
            )
        }
        val row = write.write { db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList() }.first { it.local_id == localId }
        return row.toBubble(null, me = ME)
    }

    private suspend fun AppContainer.outboxCount(): Long = write.write { db.outboxQueries.queuedCount().executeAsOne() }

    private suspend fun AppContainer.sentMediaPayload(): SendPayload {
        val row = write.write {
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList()
                .first { it.type == "media" }
                .let { db.outboxQueries.byClientIdAndOp(it.local_id, "msg.send").executeAsOne() }
        }
        return SkeinJson.decodeFromString(SendPayload.serializer(), row.payload)
    }

    private suspend fun awaitState(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean): MediaCompose =
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
            vm.media.value
        }

    private suspend fun awaitRequestState(vm: ConversationViewModel) = withContext(Dispatchers.Default) {
        vm.viewModelScope.launch { vm.state.collect {} }
        withTimeout(AWAIT_TIMEOUT_MS) { while (!vm.state.value.request) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val FIXTURE_BYTES = 1_024
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 300L
    }
}
