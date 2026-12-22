package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import chat.skein.AppContainer
import chat.skein.data.StagedMedia
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MultiDraftSendTest {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @AfterTest
    fun close() = scope.cancel()

    private data class Sent(val path: String, val caption: String?, val parent: String?)

    private fun picked(): PickedMedia {
        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(2_048)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300)
    }

    /** A controller over a signed-out container: the sends go to [send], not the store. */
    private suspend fun threeItemDraft(
        items: Int = 3,
        send: suspend (StagedMedia, String?, String?, String?) -> String,
    ): Pair<ComposerMedia, MediaCompose.Draft> {
        val platform = TestPlatform()
        val c = AppContainer(platform).also { it.appScope.cancel() }
        platform.media.nextPickBatch = { (1..items).map { PickHandle("content://pick/$it") } }
        platform.media.nextStagePick = { _, _ -> picked() }
        val media = ComposerMedia(c, scope, CID, parent = { "srv-parent" }, isRequest = { false }, send = send)
        media.setOriginalQuality(true)
        media.attachVisuals()
        val draft = await(media) { it is MediaCompose.Draft } as MediaCompose.Draft
        draft.items.forEachIndexed { i, item -> item.caption.setTextAndPlaceCursorAtEnd("caption ${i + 1}") }
        return media to draft
    }

    @Test
    fun `three items send three messages in order, each with its caption, the parent on the first`() = runTest {
        val sent = mutableListOf<Sent>()
        val (media, draft) = threeItemDraft { staged, caption, parent, _ ->
            sent += Sent(staged.path, caption, parent)
            "local-${sent.size}"
        }

        media.sendDraft()

        await(media) { it == MediaCompose.Idle }
        assertEquals(
            listOf(
                Sent(draft.items[0].staged.path, "caption 1", "srv-parent"),
                Sent(draft.items[1].staged.path, "caption 2", null),
                Sent(draft.items[2].staged.path, "caption 3", null),
            ),
            sent,
        )
        assertEquals(false, media.originalQuality.value, "HD resets after the last")
    }

    @Test
    fun `a failure on the second leaves the second and third as the draft, the second on screen`() = runTest {
        val sent = mutableListOf<Sent>()
        var calls = 0
        val (media, draft) = threeItemDraft { staged, caption, parent, _ ->
            calls++
            if (calls == 2) error("the write failed")
            sent += Sent(staged.path, caption, parent)
            "local-$calls"
        }

        media.sendDraft()

        val left = await(media) { it is MediaCompose.Draft } as MediaCompose.Draft
        assertEquals(listOf(Sent(draft.items[0].staged.path, "caption 1", "srv-parent")), sent)
        assertEquals(listOf(draft.items[1].staged.path, draft.items[2].staged.path), left.items.map { it.staged.path })
        assertEquals(0, left.index, "the first unsent item is on screen")
        assertEquals(listOf("caption 2", "caption 3"), left.items.map { it.caption.text.toString() })
        assertTrue(left.items.all { File(it.staged.path).exists() }, "nothing unsent is deleted")
    }

    @Test
    fun `leaving the chat mid-send still commits every item`() = runTest {
        data class Sent6(val path: String, val caption: String?, val parent: String?, val album: String?)
        val sent = java.util.concurrent.CopyOnWriteArrayList<Sent6>()
        val second = kotlinx.coroutines.CompletableDeferred<Unit>()
        val (media, draft) = threeItemDraft(items = 6) { staged, caption, parent, album ->
            if (sent.size == 1) second.await()
            sent += Sent6(staged.path, caption, parent, album)
            "local-${sent.size}"
        }

        media.sendDraft()
        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (sent.size < 1) delay(POLL_MS) } }
        // The chat leaves: its ViewModel is cleared, which cancels the scope and closes the
        // controller.
        scope.cancel()
        media.close()
        second.complete(Unit)

        withContext(Dispatchers.Default) { withTimeout(AWAIT_TIMEOUT_MS) { while (sent.size < 6) delay(POLL_MS) } }
        assertEquals(draft.items.map { it.staged.path }, sent.map { it.path }, "all six, in order")
        assertEquals("caption 1", sent.first().caption)
        assertEquals(listOf("srv-parent", null, null, null, null, null), sent.map { it.parent }, "the parent on the first only")
        assertEquals(1, sent.map { it.album }.toSet().size, "one album")
        kotlin.test.assertNotNull(sent.first().album)
    }

    private suspend fun await(media: ComposerMedia, predicate: (MediaCompose) -> Boolean): MediaCompose = withContext(Dispatchers.Default) {
        withTimeout(AWAIT_TIMEOUT_MS) { while (!predicate(media.media.value)) delay(POLL_MS) }
        media.media.value
    }

    private companion object {
        const val CID = "conv1"
        const val AWAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 5L
    }
}
