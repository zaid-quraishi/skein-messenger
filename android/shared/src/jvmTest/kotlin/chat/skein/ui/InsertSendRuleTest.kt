package chat.skein.ui

import androidx.compose.foundation.ExperimentalFoundationApi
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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalFoundationApi::class)
class InsertSendRuleTest {

    private val screens = TestScreens()

    @BeforeTest
    fun installMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun removeMain() {
        screens.closeAll()
        Dispatchers.resetMain()
    }

    /**
     * The whole rule's positive case: sticker-shaped, from the keyboard, sends AT ONCE — no
     * draft, no caption step — carrying the reply target that was live when it arrived, and
     * the composer's own text (unrelated to the insert) is left exactly as it was.
     */
    @Test
    fun `a keyboard sticker calls sendMedia at once with the current reply target and leaves the composer text`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        vm.composer.edit { append("half a thought") }
        val parent = c.seedIncoming("parent-1")
        vm.replyTo(parent)

        c.platform().media.nextStageInserted = { staged(borderless = true, width = 500, height = 500) }
        vm.onInserted(InsertedItem("content://x", "image/png", InsertSource.KEYBOARD, content = null))

        awaitQueued(c, 2)
        withContext(Dispatchers.Default) { withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (vm.replyTo.value != null) delay(POLL_MS) } }

        assertEquals(MediaCompose.Idle, vm.media.value, "no draft — the send-at-once path never shows a preview")
        assertNull(vm.replyTo.value, "a successful send clears the reply target, exactly as the ordinary composer does")
        assertEquals("half a thought", vm.composer.text.toString(), "the insert never touches the text already typed")

        val sentPayload = c.sentMediaPayload()
        assertEquals("parent-1", sentPayload.parentMessageId)
        assertNull(sentPayload.body, "sendMedia was called with caption = null")
    }

    /**
     * A GIF is animated but not borderless — it is not sticker-shaped — so it opens the
     * ordinary preview like any other picked photo, even though it also came from the
     * keyboard.
     */
    @Test
    fun `a keyboard GIF opens the draft preview rather than sending at once`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        c.platform().media.nextStageInserted = { staged(animated = true, borderless = false, mime = "image/gif") }
        vm.onInserted(InsertedItem("content://x", "image/gif", InsertSource.KEYBOARD, content = null))

        val draft = awaitDraft(vm)
        assertTrue(draft.staged.animated)
        assertEquals(0, c.outboxCount(), "nothing is enqueued until Send is pressed")
    }

    /**
     * Sticker-shaped from the CLIPBOARD, not the keyboard, still opens the preview — the
     * send-at-once rule is keyboard-only.
     */
    @Test
    fun `a clipboard sticker opens the draft preview, not send-at-once`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        c.platform().media.nextStageInserted = { staged(borderless = true, width = 400, height = 400) }
        vm.onInserted(InsertedItem("content://x", "image/png", InsertSource.CLIPBOARD, content = null))

        val draft = awaitDraft(vm)
        assertTrue(draft.staged.borderless)
    }

    /**
     * A failed copy/route (`stageInserted` answers null, `StagingResult.Cancelled`) sends
     * nothing and shows the "can't be sent" notice rather than silence — silence would be a
     * claimed insert (`commitContent = true`) that simply vanished.
     */
    @Test
    fun `a failed stage sends nothing and surfaces the Refused notice`() = runTest {
        val c = signedIn()
        val vm = conversation(c)

        c.platform().media.nextStageInserted = { null }
        vm.onInserted(InsertedItem("content://x", "application/zip", InsertSource.KEYBOARD, content = null))

        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.notice.value != InsertNoticeReason.Refused) delay(POLL_MS) }
        }
        assertEquals(MediaCompose.Idle, vm.media.value)
        assertEquals(0, c.outboxCount())

        vm.dismissMediaNotice()
        assertNull(vm.composerMedia.notice.value)
    }

    @Test
    fun `a keyboard sticker in an unanswered request is previewed, not accepted at once`() = runTest {
        val c = signedIn(request = true)
        val vm = conversation(c)
        awaitRequestState(vm, request = true)

        c.platform().media.nextStageInserted = { staged(borderless = true, width = 500, height = 500) }
        vm.onInserted(InsertedItem("content://x", "image/png", InsertSource.KEYBOARD, content = null))

        awaitDraft(vm)
        assertEquals(0, c.outboxCount(), "an unanswered request must not be accepted by a stray sticker tap")
    }

    @Test
    fun `a keyboard sticker sends at once once the conversation is no longer a request`() = runTest {
        val c = signedIn(request = false)
        val vm = conversation(c)
        awaitRequestState(vm, request = false)

        c.platform().media.nextStageInserted = { staged(borderless = true, width = 500, height = 500) }
        vm.onInserted(InsertedItem("content://x", "image/png", InsertSource.KEYBOARD, content = null))

        // `sendMedia` enqueues two outbox ops for one media message — `ATT_UPLOAD` then
        // `MSG_SEND` (`MessageRepository.sendMedia`) — so 2, not 1, is a successful single
        // send.
        awaitQueued(c, 2)
        assertEquals(2, c.outboxCount())
        assertEquals(MediaCompose.Idle, vm.media.value)
    }

    /**
     * A notice does not block the next insert: the item after a Rejected one stages as usual.
     */
    @Test
    fun `a notice does not block the next insert`() = runTest {
        val c = signedIn()
        val vm = conversation(c)
        c.platform().media.nextStageInserted = { null }
        vm.onInserted(InsertedItem("content://x", "application/zip", InsertSource.KEYBOARD, content = null))
        withContext(Dispatchers.Default) {
            withTimeout(AWAIT_TIMEOUT_MS) { while (vm.composerMedia.notice.value == null) delay(POLL_MS) }
        }

        c.platform().media.nextStageInserted = { staged(animated = true, mime = "image/gif") }
        vm.onInserted(InsertedItem("content://y", "image/gif", InsertSource.KEYBOARD, content = null))

        awaitDraft(vm)
        assertNull(vm.composerMedia.notice.value, "an accepted insert clears the old notice")
    }

    // --- fixtures ----------------------------------------------------------------

    private fun staged(
        animated: Boolean = false,
        borderless: Boolean = false,
        mime: String = "image/png",
        width: Int = 500,
        height: Int = 500,
    ): Inserted {
        val file = File.createTempFile("insert", ".bin").also { it.writeBytes(ByteArray(FIXTURE_BYTES)) }
        file.deleteOnExit()
        return Inserted(
            picked = PickedMedia(
                path = file.absolutePath,
                mime = mime,
                size = file.length(),
                width = width.toLong(),
                height = height.toLong(),
                animated = animated,
                borderless = borderless,
            ),
            format = if (mime == "image/gif") SniffedFormat.GIF else SniffedFormat.PNG,
            transparent = borderless,
        )
    }

    private suspend fun signedIn(request: Boolean = false): AppContainer = AppContainer(TestPlatform()).also { c ->
        c.session.save(token = "t", userId = ME, deviceId = "d1")
        c.write.write {
            if (request) {
                // `ReplyAcceptsRequestTest.signedIn`'s own shape: `upsertConversation`
                // directly, so `request` can be seeded true from the very first row — an
                // `insertStubIfAbsent` followed by a second write would leave a window where
                // this ViewModel's `state` could observe `request = false` first.
                c.db.conversationQueries.upsertConversation(
                    id = CID, type = "dm", title = null, avatarUrl = null, lastSeq = 0, lastRev = 0,
                    lastMessageAt = null, preview = null, senderId = null,
                    memberCount = null, minReadSeq = null, minDeliveredSeq = null,
                    folderId = null, archivedAt = null, disappearSeconds = null,
                    membersCanSend = null, membersCanEditInfo = null,
                    request = 1, pending = 0,
                )
            } else {
                c.db.conversationQueries.insertStubIfAbsent(CID, "dm")
            }
        }
        c.appScope.cancel()
    }

    private fun conversation(c: AppContainer): ConversationViewModel = screens.open(ConversationViewModel(c, CID))

    private fun AppContainer.platform(): TestPlatform = platform as TestPlatform

    private fun AppContainer.pickedFile(): PickedMedia {
        val file = File.createTempFile("staged", ".bin").also { it.writeBytes(ByteArray(FIXTURE_BYTES)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 800, height = 600)
    }

    private suspend fun AppContainer.seedIncoming(localId: String): Bubble {
        write.write {
            db.conversationQueries.insertStubIfAbsent(CID, "dm")
            db.messageQueries.upsertFromServer(
                localId = localId, serverId = localId, cid = CID, senderId = "peer", parentId = null,
                seq = 1, rev = 1, type = "text", body = "hi", createdAt = 1, localCreatedAt = 1,
                editedAt = null, deletedAt = null,
            )
        }
        val row = write.write { db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList() }.first { it.local_id == localId }
        return row.toBubble(null, me = ME)
    }

    private suspend fun AppContainer.outboxCount(): Long = write.write { db.outboxQueries.queuedCount().executeAsOne() }

    /**
     * The `msg.send` outbox row's own payload for the (one) media message this test sent —
     * `uploadMeta()`'s pattern in `ScheduleComposerTest`, one payload type over.
     */
    private suspend fun AppContainer.sentMediaPayload(): SendPayload {
        val row = write.write {
            db.messageQueries.messagePage(CID, Long.MAX_VALUE, 50).executeAsList()
                .first { it.type == "media" }
                .let { db.outboxQueries.byClientIdAndOp(it.local_id, "msg.send").executeAsOne() }
        }
        return SkeinJson.decodeFromString(SendPayload.serializer(), row.payload)
    }

    private suspend fun awaitDraft(vm: ConversationViewModel): MediaCompose.Draft = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (vm.media.value !is MediaCompose.Draft) delay(POLL_MS)
        }
        vm.media.value as MediaCompose.Draft
    }

    private suspend fun awaitQueued(c: AppContainer, count: Long) = withContext(Dispatchers.Default) {
        withTimeoutOrNull(AWAIT_TIMEOUT_MS) { while (c.outboxCount() < count) delay(POLL_MS) }
        assertEquals(count, c.outboxCount(), "the keyboard sticker was sent")
    }

    private suspend fun awaitState(vm: ConversationViewModel, predicate: (MediaCompose) -> Boolean) = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(vm.media.value)) delay(POLL_MS) }
    }

    /**
     * [ConversationViewModel.state] is `stateIn(viewModelScope, SharingStarted.WhileSubscribed
     * (...), ConversationUi())` — it runs its upstream `combine` only while something is
     * actually COLLECTING it, exactly like a real screen's `collectAsState()`. A bare
     * `vm.state.value` read with no collector reads the STATIC initial default forever, which
     * is what a real `ConversationScreen` never does (it collects the instant it composes) —
     * so this test starts the same kind of collector `viewModelScope` itself owns, torn down
     * with the ViewModel by [TestScreens.closeAll], before waiting for the seeded `request`
     * value to actually surface.
     */
    private suspend fun awaitRequestState(vm: ConversationViewModel, request: Boolean) = withContext(Dispatchers.Default) {
        vm.viewModelScope.launch { vm.state.collect {} }
        withTimeout(AWAIT_TIMEOUT_MS) { while (vm.state.value.request != request) delay(POLL_MS) }
    }

    private companion object {
        const val CID = "conv1"
        const val ME = "me"
        const val FIXTURE_BYTES = 1_024
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
