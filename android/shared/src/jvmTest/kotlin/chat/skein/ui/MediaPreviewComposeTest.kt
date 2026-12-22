package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import chat.skein.platform.WindowChrome
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MediaPreviewComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private class FakeWindowChrome : WindowChrome {
        val calls = mutableListOf<Boolean>()

        override fun setDarkSurround(dark: Boolean) {
            calls += dark
        }
    }

    private fun picked(): PickedMedia {
        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(2_048)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300)
    }

    private fun open(request: Boolean = false): Pair<ConversationViewModel, AppContainer> {
        val c = runBlocking {
            harness.container(listOf(wire(1))).also { c ->
                if (request) {
                    c.write.write {
                        c.db.conversationQueries.upsertConversation(
                            id = HARNESS_CID, type = "dm", title = null, avatarUrl = null, lastSeq = 1, lastRev = 1,
                            lastMessageAt = 1_000, preview = null, senderId = "peer", memberCount = 2, minReadSeq = 0,
                            minDeliveredSeq = 0, folderId = null, archivedAt = null, disappearSeconds = null, membersCanSend = 1,
                            membersCanEditInfo = 0, request = 1, pending = 0,
                        )
                    }
                }
            }
        }
        val platform = c.platform as TestPlatform
        platform.media.nextPick = { picked() }
        platform.media.nextStagePick = { _, _ -> picked() }
        return screens.open(ConversationViewModel(c, HARNESS_CID)) to c
    }

    private fun AppContainer.pickBatchOf(n: Int) {
        (platform as TestPlatform).media.nextPickBatch = { (1..n).map { PickHandle("content://pick/$it") } }
    }

    private fun ComposeUiTest.draftOf(vm: ConversationViewModel, c: AppContainer, items: Int) {
        if (items == 1) {
            runOnIdle { vm.attachVisual() }
        } else {
            c.pickBatchOf(items)
            runOnIdle { vm.attachVisuals() }
        }
        waitUntil("the draft has $items", 5_000) { (vm.media.value as? MediaCompose.Draft)?.items?.size == items }
        waitForIdle()
    }

    private fun ComposeUiTest.fields() = onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size

    private companion object {
        /** Mean luminance below which a surface reads as dark on the preview's black. */
        const val DARK = 0.3
    }

    @Test
    fun `the preview is the only field on screen`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        assertEquals(1, fields(), "the composer's field")

        draftOf(vm, c, 1)

        onNodeWithText("Add a caption…", useUnmergedTree = true).assertExists()
        assertEquals(1, fields(), "the caption alone, not the composer beside it")
    }

    @Test
    fun `the preview darkens the system bars and gives them back`() = runComposeUiTest {
        val (vm, c) = open()
        val window = FakeWindowChrome()
        (c.platform as TestPlatform).window = window
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        draftOf(vm, c, 1)
        waitUntil("darkened", 5_000) { window.calls.lastOrNull() == true }

        runOnIdle { vm.discardDraft() }
        waitUntil("given back", 5_000) { window.calls.lastOrNull() == false }
        assertEquals(listOf(true, false), window.calls)
    }

    @Test
    fun `Back with a caption asks first`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        draftOf(vm, c, 1)
        runOnIdle { vm.composerMedia.caption.setTextAndPlaceCursorAtEnd("look at this") }
        waitForIdle()

        harness.back.pressBack()

        waitUntil("the discard question", 5_000) { onAllNodesWithText("Discard 1 item?").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(vm.media.value is MediaCompose.Draft, "nothing is thrown away yet")
        onNodeWithText("Discard").performClick()
        waitUntil("discarded", 5_000) { vm.media.value == MediaCompose.Idle }
    }

    @Test
    fun `Back with one item and no caption discards it`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        draftOf(vm, c, 1)

        harness.back.pressBack()

        waitUntil("discarded", 5_000) { vm.media.value == MediaCompose.Idle }
    }

    @Test
    fun `plus adds more, and the current item's cross removes it`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        draftOf(vm, c, 2)

        c.pickBatchOf(2)
        onNodeWithContentDescription("Add more").performClick()
        waitUntil("appended", 5_000) { (vm.media.value as? MediaCompose.Draft)?.items?.size == 4 }

        onNodeWithContentDescription("Remove this item").performClick()
        waitUntil("removed", 5_000) { (vm.media.value as? MediaCompose.Draft)?.items?.size == 3 }
    }

    @Test
    fun `in a request there is no plus`() = runComposeUiTest {
        val (vm, c) = open(request = true)
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.request }
        draftOf(vm, c, 2)

        onNodeWithContentDescription("Remove this item").assertExists()
        assertEquals(0, onAllNodesWithContentDescription("Add more").fetchSemanticsNodes().size)
    }

    private fun inPreview(matcher: SemanticsMatcher) = matcher and hasAnyAncestor(hasTestTag("mediaPreview"))

    /** The mean relative luminance of what [tag] draws. */
    private fun ComposeUiTest.luminance(tag: String): Double {
        val pixels = onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
        var sum = 0.0
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) sum += pixels[x, y].luminance()
        return sum / (pixels.width * pixels.height)
    }

    @Test
    fun `in the light theme the preview's caption and panel are dark`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        draftOf(vm, c, 1)

        val pill = luminance("previewCaption")
        assertTrue(pill < DARK, "the caption pill is dark: $pill")
        onNode(inPreview(hasContentDescription("Emoji"))).performClick()
        waitForIdle()
        val panel = luminance("previewPanel")
        assertTrue(panel < DARK, "the emoji panel is dark: $panel")
    }

    @Test
    fun `the caption's emoji panel takes the keyboard's place and gives it back`() = runComposeUiTest {
        val (vm, c) = open()
        setContent { harness.Frame { Box(Modifier.size(411.dp, 350.dp)) { ConversationScreen(vm, onBack = {}) } } }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        draftOf(vm, c, 3)
        onNode(inPreview(hasSetTextAction())).performClick()
        waitForIdle()

        val hides = harness.keyboard.hides
        onNode(inPreview(hasContentDescription("Emoji"))).performClick()
        waitForIdle()
        assertEquals(hides + 1, harness.keyboard.hides, "the emoji button hides the keyboard")
        val send = onNodeWithContentDescription("Send to", substring = true)
        send.assertIsDisplayed()
        assertTrue(send.fetchSemanticsNode().size.height > 0, "Send keeps its height: ${send.fetchSemanticsNode().size}")

        val shows = harness.keyboard.shows
        onNode(inPreview(hasContentDescription("Keyboard"))).performClick()
        waitUntil("the keyboard is asked for", 5_000) { harness.keyboard.shows == shows + 1 }

        onNode(inPreview(hasContentDescription("Emoji"))).performClick()
        waitForIdle()
        assertEquals(1, onAllNodes(inPreview(hasContentDescription("Delete"))).fetchSemanticsNodes().size, "the panel is open")
        onNode(inPreview(hasSetTextAction())).performClick()
        // The keyboard rises over the panel, which goes once it has; none comes here.
        waitUntil("a tap on the caption closes it", 5_000) {
            onAllNodes(inPreview(hasContentDescription("Delete"))).fetchSemanticsNodes().isEmpty()
        }
    }
}
