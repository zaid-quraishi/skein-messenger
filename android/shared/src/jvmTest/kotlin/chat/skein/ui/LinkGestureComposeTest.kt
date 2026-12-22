package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LinkGestureComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private val body = "see https://example.com/x now"

    /** The body as drawn: the link inside a left-to-right isolate. */
    private val shown = "see \u2066https://example.com/x\u2069 now"

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "other"), wire(2, body = body))) }, HARNESS_CID),
    )

    private fun androidx.compose.ui.test.ComposeUiTest.bodyText(): SemanticsNodeInteraction = onNode(hasText(shown), useUnmergedTree = true)

    /**
     * The centre of the character at [index] of the drawn text, in the text node's own
     * coordinates.
     */
    private fun androidx.compose.ui.test.ComposeUiTest.charAt(index: Int): Offset {
        val layouts = mutableListOf<TextLayoutResult>()
        bodyText().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.first().getBoundingBox(index).center
    }

    private fun androidx.compose.ui.test.ComposeUiTest.ready(vm: ConversationViewModel) {
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText(shown), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `a tap on the URL opens it once`() = runComposeUiTest {
        ready(vm())
        val onUrl = charAt(shown.indexOf("example"))
        bodyText().performTouchInput { click(onUrl) }
        waitUntil("opened", 5_000) { harness.uris.opened.isNotEmpty() }
        runBlocking { delay(300) }
        assertEquals(listOf("https://example.com/x"), harness.uris.opened)
    }

    @Test
    fun `a long-press on the URL offers Open and Copy`() = runComposeUiTest {
        val vm = vm()
        ready(vm)
        val onUrl = charAt(shown.indexOf("example"))
        bodyText().performTouchInput { longClick(onUrl) }
        waitUntil("the link sheet shows", 5_000) {
            onAllNodes(hasText("Open link")).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(hasText("Copy link")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(vm.selection.value.isEmpty(), "a long-press on a link does not select")
    }

    @Test
    fun `a long-press on plain text selects`() = runComposeUiTest {
        ready(vm())
        val onSee = charAt(1)
        bodyText().performTouchInput { longClick(onSee) }
        awaitSelected(1)
    }

    @Test
    fun `in selection mode a tap on the URL toggles and opens nothing`() = runComposeUiTest {
        val vm = vm()
        ready(vm)
        bubbleWith("other").performTouchInput { longClick() }
        awaitSelected(1)
        val onUrl = charAt(shown.indexOf("example"))
        bodyText().performTouchInput { click(onUrl) }
        awaitSelected(2)
        assertEquals(emptyList(), harness.uris.opened)
    }

    /** Opens a chat whose last message is [text], drawn as [drawn]. */
    private fun androidx.compose.ui.test.ComposeUiTest.readyWith(text: String, drawn: String): ConversationViewModel {
        val vm = screens.open(
            ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "other"), wire(2, body = text))) }, HARNESS_CID),
        )
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText(drawn), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        return vm
    }

    private fun androidx.compose.ui.test.ComposeUiTest.charIn(drawn: String, index: Int): Offset {
        val layouts = mutableListOf<TextLayoutResult>()
        onNode(
            hasText(drawn),
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.first().getBoundingBox(index).center
    }

    @Test
    fun `a long-press on a phone number offers Call and Copy number, and copies the number`() = runComposeUiTest {
        val drawn = "call \u2066+91 98765 43210\u2069 now"
        val vm = readyWith("call +91 98765 43210 now", drawn)
        val onNumber = charIn(drawn, drawn.indexOf("98765"))
        onNode(hasText(drawn), useUnmergedTree = true).performTouchInput { longClick(onNumber) }
        waitUntil("the number's sheet", 5_000) {
            onAllNodes(hasText("Call")).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(hasText("Copy number")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(vm.selection.value.isEmpty(), "a long-press on a number does not select")
        onNode(hasText("Copy number")).performClick()
        waitUntil("copied", 5_000) { harness.clipboard.copied != null }
        assertEquals("+919876543210", harness.clipboard.copied?.text, "the number, with no tel:")
    }

    @Test
    fun `a long-press on an email address offers Send email and Copy address, and copies the address`() = runComposeUiTest {
        val drawn = "mail \u2066priya@skein.example\u2069 now"
        val vm = readyWith("mail priya@skein.example now", drawn)
        val onAddress = charIn(drawn, drawn.indexOf("skein"))
        onNode(hasText(drawn), useUnmergedTree = true).performTouchInput { longClick(onAddress) }
        waitUntil("the address's sheet", 5_000) {
            onAllNodes(hasText("Send email")).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(hasText("Copy address")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(vm.selection.value.isEmpty(), "a long-press on an address does not select")
        onNode(hasText("Copy address")).performClick()
        waitUntil("copied", 5_000) { harness.clipboard.copied != null }
        assertEquals("priya@skein.example", harness.clipboard.copied?.text, "the address, with no mailto:")
    }

    @Test
    fun `the link is an accessibility action on the bubble`() = runComposeUiTest {
        ready(vm())
        val actions = bubbleWith(shown).fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertTrue("Open link: example.com/x" in actions, "actions: $actions")
    }
}
