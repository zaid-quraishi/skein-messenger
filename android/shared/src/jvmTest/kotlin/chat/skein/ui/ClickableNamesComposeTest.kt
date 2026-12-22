package chat.skein.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import chat.skein.AppContainer
import chat.skein.net.WireAttachment
import chat.skein.platform.PickHandle
import chat.skein.platform.PickedMedia
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ClickableNamesComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.open(
        messages: List<chat.skein.net.WireMessage> = listOf(wire(1, body = "hello"), wire(2, body = "mine", sender = HARNESS_ME)),
        prepare: (AppContainer) -> Unit = {},
    ): ConversationViewModel {
        val c = runBlocking { harness.container(messages) }.also(prepare)
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        waitForIdle()
        return vm
    }

    /**
     * Every clickable node, in every window (a sheet is its own), that is unnamed or too
     * small.
     */
    private fun ComposeUiTest.problems(): List<String> {
        val clickable = SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)
        return onAllNodes(clickable).fetchSemanticsNodes().mapNotNull { node -> problem(node) }
    }

    private fun ComposeUiTest.problem(node: SemanticsNode): String? {
        val said = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ") +
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        val bounds = node.touchBoundsInRoot
        val (w, h) = with(density) { bounds.width.toDp() to bounds.height.toDp() }
        return when {
            said.isBlank() -> "unnamed ${node.config}"
            w < MIN - SLACK || h < MIN - SLACK -> "\"$said\" is $w x $h"
            else -> null
        }
    }

    @Test
    fun `with a message selected`() = runComposeUiTest {
        open()
        bubbleWith("hello").performTouchInput { longClick() }
        waitForIdle()
        assertEquals(emptyList(), problems())
    }

    @Test
    fun `with the emoji panel open`() = runComposeUiTest {
        open()
        onNodeWithContentDescription("Emoji").performClick()
        waitForIdle()
        assertEquals(emptyList(), problems())
    }

    @Test
    fun `with the attach sheet open`() = runComposeUiTest {
        open()
        onNodeWithContentDescription("Attach").performClick()
        waitForIdle()
        assertEquals(emptyList(), problems())
    }

    /** A GIF from the peer: the recent-GIFs tab lists it. */
    private fun gif(seq: Long) = wire(
        seq,
        body = null,
        type = "media",
        attachment = WireAttachment(
            id = "att-$seq",
            kind = "image",
            mime = "image/gif",
            size = 100 + seq,
            width = 200,
            height = 100,
            animated = true,
            borderless = false,
        ),
    )

    @Test
    fun `with the GIFs tab open`() = runComposeUiTest {
        val vm = open(listOf(wire(1, body = "hello"), gif(2), gif(3)))
        onNodeWithContentDescription("Emoji").performClick()
        onNodeWithText("GIFs").performClick()
        waitUntil("two recent GIFs", 5_000) { vm.recentGifs.value.size == 2 }
        waitForIdle()
        assertEquals(emptyList(), problems())
    }

    @Test
    fun `with a three-item preview open`() = runComposeUiTest {
        val vm = open { c ->
            val media = (c.platform as TestPlatform).media
            media.nextStagePick = { _, _ -> picked() }
            media.nextPickBatch = { (1..3).map { PickHandle("content://pick/$it") } }
        }
        runOnIdle { vm.attachVisuals() }
        waitUntil("three items", 5_000) { (vm.media.value as? MediaCompose.Draft)?.items?.size == 3 }
        waitForIdle()
        assertEquals(emptyList(), problems())
        onNodeWithContentDescription("Photo 1 of 3").assertIsSelected()
    }

    @Test
    fun `a preview is no button, and nothing of the chat under it can be read`() = runComposeUiTest {
        val vm = open(listOf(wire(1, body = "hello under"))) { c ->
            val media = (c.platform as TestPlatform).media
            media.nextStagePick = { _, _ -> picked() }
            media.nextPickBatch = { (1..2).map { PickHandle("content://pick/$it") } }
        }
        runOnIdle { vm.attachVisuals() }
        waitUntil("two items", 5_000) { (vm.media.value as? MediaCompose.Draft)?.items?.size == 2 }
        waitForIdle()

        val root = onNodeWithTag("mediaPreview", useUnmergedTree = true)
        root.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        val rootBounds = root.fetchSemanticsNode().boundsInRoot
        val screenSized = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()
            .filter { it.boundsInRoot == rootBounds }
        assertEquals(emptyList(), screenSized.map { it.config.toString() }, "no screen-sized button")
        // The tree a screen reader is given: a cleared subtree is kept in the unmerged tree,
        // marked.
        assertEquals(0, onAllNodesWithText("hello under").fetchSemanticsNodes().size, "the chat is not read")
        assertEquals(0, onAllNodesWithContentDescription("Back").fetchSemanticsNodes().size, "nor its header")
    }

    private fun picked(): PickedMedia {
        val file = File.createTempFile("pick", ".jpg").also { it.writeBytes(ByteArray(2_048)) }
        file.deleteOnExit()
        return PickedMedia(path = file.absolutePath, mime = "image/jpeg", size = file.length(), width = 400, height = 300)
    }

    private companion object {
        val MIN = 48.dp

        /** Layout rounding: a 48dp target can measure a hair under at a fractional density. */
        val SLACK = 0.5.dp
    }
}
