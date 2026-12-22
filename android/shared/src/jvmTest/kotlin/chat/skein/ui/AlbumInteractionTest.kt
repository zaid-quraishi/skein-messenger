package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.net.WireAttachment
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AlbumInteractionTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun photo(seq: Long) = wire(
        seq,
        body = null,
        sender = HARNESS_ME,
        type = "media",
        attachment = WireAttachment(id = "att-$seq", kind = "image", mime = "image/jpeg", size = 1_000, width = 400, height = 300),
    )

    private fun vm() = screens.open(ConversationViewModel(runBlocking { harness.container((1L..6L).map(::photo)) }, HARNESS_CID))

    @Test
    fun `a long-press selects all six, and the bar offers Forward, Star and Delete but no Reply`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.rows.any { it.album != null } }
        waitForIdle()

        onNodeWithTag(ALBUM_TAG, useUnmergedTree = true).performTouchInput { longClick() }

        waitUntil("all six are selected", 5_000) { vm.selection.value.size == 6 }
        onNodeWithContentDescription("Forward").assertExists()
        onNodeWithContentDescription("Star").assertExists()
        onNodeWithContentDescription("Delete").assertExists()
        assertEquals(0, onAllNodesWithContentDescription("Reply").fetchSemanticsNodes().size)
    }

    @Test
    fun `a swipe replies to the newest member`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { vm.state.value.rows.any { it.album != null } }
        waitForIdle()
        val newest = vm.state.value.rows.first { it.album != null }.bubble

        val px = 80f * density.density
        onNodeWithTag(ALBUM_TAG, useUnmergedTree = true).performTouchInput { swipe(center, center + Offset(px, 0f), 300) }

        waitUntil("the reply target is set", 5_000) { vm.replyTo.value != null }
        assertEquals(newest.serverId, vm.replyTo.value?.messageId)
    }
}
