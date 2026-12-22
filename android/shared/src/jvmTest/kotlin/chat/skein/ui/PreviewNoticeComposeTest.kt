package chat.skein.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalTestApi::class, ExperimentalFoundationApi::class)
class PreviewNoticeComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun file(bytes: Int): File = File.createTempFile("pick", ".jpg").also {
        it.writeBytes(ByteArray(bytes))
        it.deleteOnExit()
    }

    private fun picked(bytes: Int = 2_048): PickedMedia {
        val f = file(bytes)
        return PickedMedia(path = f.absolutePath, mime = "image/jpeg", size = f.length(), width = 400, height = 300)
    }

    /** Five picks, the third one byte over the image cap. */
    private fun container(): AppContainer = runBlocking { harness.container(listOf(wire(1))) }.also { c ->
        val media = (c.platform as TestPlatform).media
        media.nextPick = { picked() }
        media.nextPickBatch = { (1..5).map { PickHandle("content://pick/$it") } }
        media.nextStagePick = { handle, _ -> picked(if (handle.uri.endsWith("/3")) (MediaCaps.IMAGE_BYTES + 1).toInt() else 2_048) }
    }

    private fun ComposeUiTest.inPreview(text: String) =
        onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag(PREVIEW)), useUnmergedTree = true).fetchSemanticsNodes()

    private fun ComposeUiTest.anywhere(text: String) = onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes()

    private fun ComposeUiTest.awaitDraft(controller: ComposerMedia, items: Int) {
        waitUntil("a draft of $items", 5_000) { (controller.media.value as? MediaCompose.Draft)?.items?.size == items }
        waitForIdle()
    }

    @Test
    fun `in the conversation the preview says an item was left out`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(container(), HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        runOnIdle { vm.attachVisuals() }
        awaitDraft(vm.composerMedia, 4)

        onNode(hasText(LEFT_OUT) and hasAnyAncestor(hasTestTag(PREVIEW)), useUnmergedTree = true).assertExists()
        onNode(hasText(LEFT_OUT) and hasAnyAncestor(hasTestTag(PREVIEW)), useUnmergedTree = true).assertIsDisplayedInTree()
    }

    @Test
    fun `in a thread the preview says an item was left out`() = runComposeUiTest {
        val c = container()
        val root =
            runBlocking {
                c.write.write { c.db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 10).executeAsList().first().local_id }
            }
        val vm = screens.open(ThreadViewModel(c, HARNESS_CID, root))
        setContent { harness.Frame { ThreadScreen(vm, onBack = {}) } }
        waitUntil("the root", 5_000) { vm.hasRoot() }

        runOnIdle { vm.composerMedia.attachVisuals() }
        awaitDraft(vm.composerMedia, 4)

        assertEquals(1, inPreview(LEFT_OUT).size, "the left-out line inside the preview")
    }

    @Test
    fun `a keyboard item too large for a one-photo preview is said inside it, and the photo stays`() = runComposeUiTest {
        val c = container()
        val big = file((MediaCaps.IMAGE_BYTES + 1).toInt())
        (c.platform as TestPlatform).media.nextStageInserted = {
            Inserted(
                picked = PickedMedia(
                    path = big.absolutePath,
                    mime = "image/gif",
                    size = big.length(),
                    width = 400,
                    height = 300,
                    animated = true,
                ),
                format = SniffedFormat.GIF,
                transparent = false,
            )
        }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnIdle { vm.attachVisual() }
        awaitDraft(vm.composerMedia, 1)
        val photo = (vm.media.value as MediaCompose.Draft).staged.path

        runOnIdle { vm.onInserted(InsertedItem("content://gif", "image/gif", InsertSource.KEYBOARD, content = null)) }
        waitUntil("the too-large notice", 5_000) { vm.composerMedia.notice.value == InsertNoticeReason.TooLarge }
        waitForIdle()

        assertNotNull(vm.composerMedia.noticeDetail.value)
        assertEquals(1, inPreview(LEFT_OUT).size, "the too-large line inside the preview")
        assertEquals(photo, (vm.media.value as MediaCompose.Draft).staged.path, "the photo stays")
    }

    @Test
    fun `a discarded draft takes its left-out line with it`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(container(), HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnIdle { vm.attachVisuals() }
        awaitDraft(vm.composerMedia, 4)

        runOnIdle { vm.discardDraft() }
        waitUntil("the preview closes", 5_000) { vm.media.value == MediaCompose.Idle }
        waitForIdle()

        assertEquals(0, anywhere(LEFT_OUT).size, "no stale line in the composer")
    }

    @Test
    fun `in Hindi a photo left out for its size is said in Hindi`() {
        val before = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("hi"))
        try {
            runComposeUiTest {
                val vm = screens.open(ConversationViewModel(container(), HARNESS_CID))
                setContent { harness.Screen(vm) }
                waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
                runOnIdle { vm.attachVisuals() }
                awaitDraft(vm.composerMedia, 4)
                val line = onAllNodes(
                    androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.LiveRegion) and
                        hasAnyAncestor(hasTestTag(PREVIEW)),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().single()
                    .config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString("") { it.text }
                val latin = line.replace("MB", "").replace("kB", "").filter { it in 'A'..'Z' || it in 'a'..'z' }
                assertEquals("", latin, "no English in: $line")
            }
        } finally {
            java.util.Locale.setDefault(before)
        }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.assertIsDisplayedInTree() = apply {
        val node = fetchSemanticsNode()
        kotlin.test.assertTrue(node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f, "the line has a size: ${node.boundsInRoot}")
    }

    private companion object {
        const val PREVIEW = "mediaPreview"

        /**
         * One photo left out for its size is named as a paste's is, one byte over the 10 MB
         * limit here, which reads as the limit at one decimal.
         */
        const val LEFT_OUT = "Photo is too large to send: 10.0 MB (max 10.0 MB)"
    }
}
