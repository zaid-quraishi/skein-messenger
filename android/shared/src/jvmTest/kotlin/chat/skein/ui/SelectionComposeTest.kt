package chat.skein.ui

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.net.WireAttachment
import chat.skein.net.WireLocation
import chat.skein.net.WirePoll
import chat.skein.net.WirePollOption
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SelectionComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun seed() = runBlocking {
        harness.container(
            listOf(
                wire(1, body = "first"),
                wire(
                    2,
                    body = null,
                    type = "media",
                    attachment = WireAttachment(id = "a2", kind = "image", mime = "image/jpeg", size = 10, width = 400, height = 300),
                ),
                wire(3, body = "a reply", parent = "srv-1"),
                wire(4, body = "Dinner?", type = "poll", poll = WirePoll(options = listOf(WirePollOption("Yes"), WirePollOption("No")))),
            ),
        )
    }

    @Test
    fun `a long-press selects with one haptic, a tap adds a second, Back clears and keeps the chat`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(seed(), HARNESS_CID))
        var left = false
        setContent { harness.Screen(vm, onBack = { left = true }) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        // The ViewModel's flows run on the platform's main dispatcher, which `waitForIdle`
        // does not track, so every assertion on what they drive waits for it.
        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("the bar shows 1", 5_000) { countText() == "1" }
        onNodeWithTag(SelectionTags.COUNT, useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("1 selected")))
        assertEquals(1, harness.haptics.events.count { it == HapticFeedbackType.LongPress }, "one LongPress")

        bubbleWith("a reply").performClick()
        waitUntil("the bar shows 2", 5_000) { countText() == "2" }

        harness.back.pressBack()
        waitUntil("Back took the bar away", 5_000) { countText() == null }
        assertFalse(left, "Back cleared the selection and did not leave the chat")
    }

    @Test
    fun `in selection mode a tap on a photo, a quote or a poll option selects and opens nothing`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(seed(), HARNESS_CID))
        val opened = mutableListOf<String>()
        setContent { harness.Screen(vm, onViewImage = { opened += it }) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        awaitSelected(1)

        onNodeWithTag(BubbleTags.MEDIA, useUnmergedTree = true).performClick()
        waitUntil("the photo's row is selected", 5_000) { "srv-2" in vm.selection.value }
        assertEquals(emptyList(), opened, "and the viewer did not open")

        onNodeWithTag(BubbleTags.QUOTE, useUnmergedTree = true).performClick()
        waitUntil("the quote's row is selected", 5_000) { "srv-3" in vm.selection.value }
        assertNull(vm.jump.value, "and it did not jump")

        onNodeWithText("Yes", useUnmergedTree = true).performClick()
        waitUntil("the poll's row is selected", 5_000) { "srv-4" in vm.selection.value }
        runBlocking { delay(SETTLE_MS) } // a vote would have written its optimistic row by now
        assertFalse(vm.state.value.bubbles.single { it.localId == "srv-4" }.poll?.voted ?: false, "and nothing was voted")
    }

    @Test
    fun `a long-press on a location card selects its message, where a tap outside selection opens the map`() = runComposeUiTest {
        val c = runBlocking {
            harness.container(
                listOf(wire(1, body = "first"), wire(2, body = null, type = "location").copy(location = WireLocation(LAT, LNG, "Cafe"))),
            )
        }
        val maps = (c.platform as TestPlatform).media
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        val coordinate = formatCoordinate(LAT, LNG)
        waitUntil("the card", 5_000) { onAllNodes(hasText(coordinate), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val card = onNodeWithText(coordinate, useUnmergedTree = true)

        card.performClick()
        waitUntil("a tap opens the map", 5_000) { maps.openedLocations == listOf(LAT to LNG) }
        assertTrue(vm.selection.value.isEmpty(), "and selects nothing")

        card.performTouchInput { longClick() }
        waitUntil("a long-press selects the card's message", 5_000) { vm.selection.value == setOf("srv-2") }
        assertEquals(1, harness.haptics.events.count { it == HapticFeedbackType.LongPress }, "with one LongPress")

        card.performClick()
        waitUntil("a tap while selecting toggles it off", 5_000) { vm.selection.value.isEmpty() }
        assertEquals(1, maps.openedLocations.size, "and neither the long-press nor that tap opened the map")
    }

    private companion object {
        const val SETTLE_MS = 300L
        const val LAT = 39.2432
        const val LNG = -123.1541
    }

    /** The bar's count, or null while no bar is drawn. */
    private fun androidx.compose.ui.test.ComposeUiTest.countText(): String? =
        onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.TestTag, SelectionTags.COUNT), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .singleOrNull()
            ?.config
            ?.get(SemanticsProperties.Text)
            ?.joinToString("")
}
