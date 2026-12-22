package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class SelectTextComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()
    private val body = "Tickets are booked for all five of us"

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    /**
     * Foundation's selection handles carry this property; its key is internal, so it is
     * matched by name.
     */
    private val selectionHandle =
        SemanticsMatcher("a selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } }

    @Test
    fun `Select text opens the body where its words can be selected`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = body))) }, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText(body)).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith(body).performTouchInput { longClick() }
        awaitSelected(1)
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Select text").performClick()
        waitUntil("the sheet shows the body", 5_000) {
            onAllNodes(
                hasText(body) and hasAnyAncestor(hasTestTag(SelectTextTags.SHEET)),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }

        onNode(hasText(body) and hasAnyAncestor(hasTestTag(SelectTextTags.SHEET)), useUnmergedTree = true).performTouchInput { longClick() }
        // The platform's own selection: a long-press selects a word and draws its two handles.
        waitUntil("a word is selected, with its handles", 5_000) {
            onAllNodes(selectionHandle, useUnmergedTree = true).fetchSemanticsNodes().size == 2
        }
    }
}
