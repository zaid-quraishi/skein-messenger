package chat.skein.ui

import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.net.WireAttachment
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DoubleTapReactComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(
            runBlocking {
                harness.container(
                    listOf(
                        wire(1, body = "hello"),
                        wire(
                            2,
                            body = null,
                            type = "media",
                            attachment = WireAttachment(
                                id = "a2",
                                kind = "image",
                                mime = "image/jpeg",
                                size = 10,
                                width = 400,
                                height = 300,
                            ),
                        ),
                        wire(3, body = "see https://example.com/x"),
                    ),
                )
            },
            HARNESS_CID,
        ),
    )

    @Test
    fun `a double tap on a text bubble hearts it`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("hello")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("hello").performTouchInput { doubleClick() }
        waitUntil("❤️ is mine", 5_000) { mine(vm, "srv-1") == "❤️" }
        assertTrue(HapticFeedbackType.Confirm in harness.haptics.events, "a Confirm haptic")
    }

    @Test
    fun `a double tap on a photo opens it and does not react`() = runComposeUiTest {
        val vm = vm()
        val opened = mutableListOf<String>()
        setContent { harness.Screen(vm, onViewImage = { opened += it }) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("hello")).fetchSemanticsNodes().isNotEmpty() }

        onNodeWithTag(BubbleTags.MEDIA, useUnmergedTree = true).performTouchInput { doubleClick() }
        waitUntil("the viewer opened", 5_000) { opened.isNotEmpty() }
        settle()
        assertNull(mine(vm, "srv-2"))
    }

    @Test
    fun `a double tap on a bubble with a link does not react`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("hello")).fetchSemanticsNodes().isNotEmpty() }

        // The link is drawn inside a left-to-right isolate.
        bubbleWith("see \u2066https://example.com/x\u2069").performTouchInput { doubleClick() }
        settle()
        assertNull(mine(vm, "srv-3"))
    }

    /** Long enough for a reaction's optimistic row to land, were one written. */
    private fun settle() = runBlocking { delay(500) }

    private fun mine(vm: ConversationViewModel, id: String) =
        vm.state.value.bubbles.single { it.localId == id }.reactions.singleOrNull { it.mine }?.emoji
}
