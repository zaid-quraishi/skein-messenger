package chat.skein.ui

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class LocationConfirmComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun ComposeUiTest.open(): Pair<ConversationViewModel, AppContainer> {
        val c = runBlocking { harness.container(listOf(wire(1))) }
        (c.platform as TestPlatform).media.location = LAT to LNG
        val vm = screens.open(ConversationViewModel(c, HARNESS_CID))
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.bubbles.isNotEmpty() }
        return vm to c
    }

    private fun AppContainer.locations(): Int = runBlocking {
        write.write { db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 50).executeAsList().count { it.type == "location" } }
    }

    private fun ComposeUiTest.tapLocation() {
        onNodeWithContentDescription("Attach").performClick()
        waitForIdle()
        onNodeWithText("Location").performClick()
        waitUntil("the confirm shows", 5_000) { onAllNodesWithText("Send your current location?").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun `the tile shows the spot and sends nothing until asked, and Cancel sends nothing`() = runComposeUiTest {
        val (_, c) = open()
        tapLocation()

        onNode(hasText(formatCoordinate(LAT, LNG), substring = true) and hasAnyAncestor(isDialog())).assertExists()
        waitForIdle()
        assertEquals(0, c.locations(), "nothing is sent before the answer")

        onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        waitForIdle()
        assertEquals(0, c.locations(), "Cancel sends nothing")
        assertEquals(0, onAllNodesWithText("Send your current location?").fetchSemanticsNodes().size, "and closes it")
    }

    @Test
    fun `Send sends the spot it showed`() = runComposeUiTest {
        val (vm, c) = open()
        tapLocation()

        onNode(hasText("Send") and hasAnyAncestor(isDialog())).performClick()
        waitUntil("one location is sent", 5_000) { c.locations() == 1 }
        waitUntil("the spot shown", 5_000) { vm.state.value.bubbles.any { it.location == BubbleLocation(LAT, LNG, null) } }
    }

    @Test
    fun `the typed text stays after a location, a contact and a poll`() = runComposeUiTest {
        val (vm, c) = open()
        runBlocking { c.write.write { c.db.userQueries.upsertUser("dev", "dev_patel", "Dev Patel", null, null, 0L) } }
        runOnUiThread { vm.composer.setTextAndPlaceCursorAtEnd("meet me here") }

        tapLocation()
        onNode(hasText("Send") and hasAnyAncestor(isDialog())).performClick()
        waitUntil("the location is sent", 5_000) { c.locations() == 1 }
        waitForIdle()
        assertEquals("meet me here", vm.composer.text.toString(), "after a location")

        onNodeWithContentDescription("Attach").performClick()
        waitForIdle()
        onNodeWithText("Contact").performClick()
        waitUntil("the picker", 5_000) { onAllNodesWithText("Dev Patel").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Dev Patel").performClick()
        waitUntil("the card is sent", 5_000) { c.typed("contact") == 1 }
        waitForIdle()
        assertEquals("meet me here", vm.composer.text.toString(), "after a contact")

        onNodeWithContentDescription("Attach").performClick()
        waitForIdle()
        onNodeWithText("Poll").performClick()
        waitUntil("the poll sheet", 5_000) { onAllNodesWithText("New poll").fetchSemanticsNodes().isNotEmpty() }
        onNode(hasSetTextAction() and hasText("Question")).performTextInput("Where?")
        onNode(hasSetTextAction() and hasText("Option 1")).performTextInput("Here")
        onNode(hasSetTextAction() and hasText("Option 2")).performTextInput("There")
        onNode(hasText("Create") and hasAnyAncestor(isDialog())).performClick()
        waitUntil("the poll is sent", 5_000) { c.typed("poll") == 1 }
        waitForIdle()
        assertEquals("meet me here", vm.composer.text.toString(), "after a poll")
    }

    private fun AppContainer.typed(type: String): Int = runBlocking {
        write.write { db.messageQueries.messagePage(HARNESS_CID, Long.MAX_VALUE, 50).executeAsList().count { it.type == type } }
    }

    private companion object {
        const val LAT = 12.9716
        const val LNG = 77.5946
    }
}
