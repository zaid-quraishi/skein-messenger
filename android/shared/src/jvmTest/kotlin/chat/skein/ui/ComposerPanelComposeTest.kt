package chat.skein.ui

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ComposerPanelComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "mine to edit", sender = HARNESS_ME))) }, HARNESS_CID),
    )

    private fun androidx.compose.ui.test.ComposeUiTest.panelShown() =
        onAllNodes(hasTestTag(PanelTags.PANEL), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `the emoji toggle opens the panel at the stored height, and the field closes it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }

        onNodeWithContentDescription("Emoji").performClick()
        waitUntil("the panel shows", 5_000) { panelShown() }
        val height = onNodeWithTag(PanelTags.PANEL, useUnmergedTree = true).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        assertTrue(abs(height.value - DEFAULT_PANEL_HEIGHT.value) <= 1f, "panel height $height")

        onNode(hasSetTextAction()).performClick()
        waitUntil("the field closed the panel", 5_000) { !panelShown() }
    }

    /**
     * Found on the emulator: with the field never focused, "Search GIFs with your keyboard"
     * (and ⌨) focused the field but brought no keyboard. The keyboard was asked for in the
     * same moment as the focus, before the field's input session existed, and Android drops
     * such a request. The field takes focus, and the keyboard is asked for on a later frame.
     */
    @Test
    fun `Search GIFs with your keyboard focuses the field, then asks for the keyboard a frame later`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        onNode(hasSetTextAction()).assertIsNotFocused()

        onNodeWithContentDescription("Emoji").performClick()
        waitUntil("the panel shows", 5_000) { panelShown() }
        onNodeWithText("GIFs").performClick()
        waitForIdle()
        val before = harness.keyboard.shows

        mainClock.autoAdvance = false
        onNodeWithText("Search GIFs with your keyboard").performClick()
        assertEquals(before, harness.keyboard.shows, "not in the moment of the focus request")
        repeat(3) { mainClock.advanceTimeByFrame() }
        assertEquals(before + 1, harness.keyboard.shows, "but on a frame after it")
        mainClock.autoAdvance = true

        waitUntil("the field has focus", 5_000) {
            onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * Found on the emulator: the height was remembered per chat, so a chat opened after the
     * keyboard had been seen elsewhere still opened its panel at 280dp, and the composer
     * jumped when the keyboard came. Messengers keep the keyboard's height for the whole app.
     */
    @Test
    fun `a keyboard seen in one chat sets the panel's height in the next`() = runComposeUiTest {
        var first by mutableStateOf(true)
        var height = 0.dp
        setContent {
            val focus = remember { FocusRequester() }
            if (first) {
                // Seen for the chat's own message field: it has the focus.
                val panel = rememberPanelState(focus, keyboard = { 331.dp.roundToPx() })
                BasicTextField(rememberTextFieldState(), Modifier.focusRequester(focus).then(panel.field))
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else {
                height = rememberPanelState(focus).height
            }
        }
        waitForIdle()
        mainClock.advanceTimeBy(1_000) // the keyboard settles there
        first = false
        waitForIdle()
        try {
            assertEquals(331.dp, height)
        } finally {
            KeyboardHeight.forget()
        }
    }

    @Test
    fun `Back closes the panel, then the edit, then leaves the chat`() = runComposeUiTest {
        val vm = vm()
        var left = false
        setContent { harness.Screen(vm, onBack = { left = true }) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        runOnUiThread { vm.beginEdit(vm.state.value.bubbles.single()) }
        waitUntil(timeoutMillis = 5_000) { vm.editing.value != null }

        onNodeWithContentDescription("Emoji").performClick()
        waitUntil("the panel shows", 5_000) { panelShown() }

        harness.back.pressBack()
        waitUntil("the first Back closed the panel", 5_000) { !panelShown() }
        assertNotNull(vm.editing.value, "and only the panel")

        waitForIdle()
        harness.back.pressBack()
        waitUntil("the second Back cancelled the edit", 5_000) { vm.editing.value == null }
        assertFalse(left, "and only the edit")

        // A Back is pressed on a drawn frame: the handlers' enabled flags follow the
        // recomposition.
        waitForIdle()
        harness.back.pressBack()
        waitUntil("the third Back left the chat", 5_000) { left }
        assertEquals(true, left)
    }

    @Test
    fun `the showing sticker pack is the selected one`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "hi"))) }
        runBlocking {
            c.write.write {
                c.db.stickerQueries.insertPack("p1", "moods", "Moods", 1, null, null, null)
                c.db.stickerQueries.insertSticker("stk-1", "p1", 0, 512, 512, null, 0)
                c.db.stickerQueries.insertPack("p2", "cats", "Cats", 1, null, null, null)
                c.db.stickerQueries.insertSticker("stk-2", "p2", 0, 512, 512, null, 0)
            }
        }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        onNodeWithContentDescription("Emoji").performClick()
        onNodeWithText("Stickers").performClick()
        waitUntil("the packs", 5_000) { onAllNodesWithContentDescription("Cats").fetchSemanticsNodes().isNotEmpty() }

        val first = vm.stickerPacks.value.first().title
        val second = vm.stickerPacks.value.last().title
        onNodeWithContentDescription(first).assertIsSelected()
        onNodeWithContentDescription(second).assertIsNotSelected()
        onNodeWithContentDescription(second).performClick()
        waitForIdle()
        onNodeWithContentDescription(second).assertIsSelected()
        onNodeWithContentDescription(first).assertIsNotSelected()
    }

    @Test
    fun `the panel is Emoji only in a request and during an edit`() = runComposeUiTest {
        val c = runBlocking { harness.container(listOf(wire(1, body = "mine to edit", sender = HARNESS_ME), wire(2, body = "hi"))) }
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.size == 2 }

        onNodeWithContentDescription("Emoji").performClick()
        waitForIdle()
        assertTrue(onAllNodesWithText("Stickers").fetchSemanticsNodes().isNotEmpty(), "the control: an ordinary chat offers stickers")
        onNodeWithContentDescription("Keyboard").performClick()

        runOnIdle { vm.beginEdit(vm.state.value.bubbles.first { it.mine }) }
        waitForIdle()
        onNodeWithContentDescription("Emoji").performClick()
        waitForIdle()
        assertTrue(onAllNodesWithText("Stickers").fetchSemanticsNodes().isEmpty(), "no stickers during an edit")
        assertTrue(onAllNodesWithText("GIFs").fetchSemanticsNodes().isEmpty(), "no GIFs during an edit")
        runOnIdle { vm.cancelEdit() }
        waitForIdle()

        runBlocking {
            c.write.write {
                c.db.conversationQueries.upsertConversation(
                    id = HARNESS_CID, type = "dm", title = null, avatarUrl = null, lastSeq = 2, lastRev = 2,
                    lastMessageAt = null, preview = null, senderId = null, memberCount = 2,
                    minReadSeq = null, minDeliveredSeq = null, folderId = null, archivedAt = null,
                    disappearSeconds = null, membersCanSend = null, membersCanEditInfo = null, request = 1, pending = 0,
                )
            }
        }
        waitUntil("a request", 5_000) { vm.state.value.request }
        waitForIdle()
        if (onAllNodesWithContentDescription(
                "Emoji",
            ).fetchSemanticsNodes().isNotEmpty()
        ) {
            onNodeWithContentDescription("Emoji").performClick()
        }
        waitForIdle()
        assertTrue(onAllNodesWithText("Stickers").fetchSemanticsNodes().isEmpty(), "no stickers in a request")
        assertTrue(onAllNodesWithText("GIFs").fetchSemanticsNodes().isEmpty(), "no GIFs in a request")
    }
}
