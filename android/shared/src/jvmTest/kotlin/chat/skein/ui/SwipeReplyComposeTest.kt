package chat.skein.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class SwipeReplyComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    private fun vm() = screens.open(
        ConversationViewModel(runBlocking { harness.container(listOf(wire(1, body = "first"), wire(2, body = "second"))) }, HARNESS_CID),
    )

    private fun androidx.compose.ui.test.ComposeUiTest.swipeOn(text: String, dp: Float) {
        val px = dp * density.density
        bubbleWith(text).performTouchInput { swipe(center, center + Offset(px, 0f), 300) }
    }

    @Test
    fun `an 80dp swipe replies with one threshold haptic and focuses the composer`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        swipeOn("first", 80f)
        waitUntil("the reply target is set", 5_000) { vm.replyTo.value?.messageId == "srv-1" }
        assertEquals(1, harness.haptics.events.count { it == HapticFeedbackType.GestureThresholdActivate }, "one threshold haptic")
        waitForIdle()
        onNode(hasSetTextAction()).assertIsFocused()
    }

    @Test
    fun `a 40dp swipe does not reply`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        swipeOn("first", 40f)
        settle()
        assertNull(vm.replyTo.value)
    }

    @Test
    fun `right to left, a leftward swipe replies`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm, rtl = true) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        swipeOn("first", -80f)
        waitUntil("the reply target is set", 5_000) { vm.replyTo.value?.messageId == "srv-1" }
    }

    @Test
    fun `no swipe in selection mode`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("selection mode", 5_000) { onAllNodes(hasTestTag(SelectionTags.COUNT)).fetchSemanticsNodes().isNotEmpty() }
        swipeOn("second", 80f)
        settle()
        assertNull(vm.replyTo.value)
    }

    @Test
    fun `the row's Reply accessibility action replies`() = runComposeUiTest {
        val vm = vm()
        setContent { harness.Screen(vm) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("first")).fetchSemanticsNodes().isNotEmpty() }

        val actions = bubbleWith("first").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        val reply = actions.single { it.label == "Reply" }
        runOnUiThread { reply.action() }
        waitUntil("the reply target is set", 5_000) { vm.replyTo.value?.messageId == "srv-1" }
    }

    private fun gated(blocked: Boolean): ConversationViewModel {
        val c = runBlocking {
            harness.container(listOf(wire(1, body = "first"), wire(2, body = "second"))).also { c ->
                c.write.write {
                    c.db.conversationQueries.upsertConversation(
                        id = HARNESS_CID, type = if (blocked) "dm" else "group", title = if (blocked) null else "Notices",
                        avatarUrl = null, lastSeq = 2, lastRev = 2, lastMessageAt = 1_000, preview = null, senderId = "peer",
                        memberCount = 2, minReadSeq = 0, minDeliveredSeq = 0, folderId = null, archivedAt = null,
                        disappearSeconds = null, membersCanSend = if (blocked) 1 else 0, membersCanEditInfo = 0, request = 0, pending = 0,
                    )
                    c.db.participantQueries.upsertRosterMember(HARNESS_CID, HARNESS_ME, "member", 1)
                    c.db.participantQueries.upsertRosterMember(HARNESS_CID, "peer", if (blocked) "member" else "admin", 1)
                    if (blocked) c.db.blockQueries.upsertBlock("peer", 1_000L)
                }
            }
        }
        return screens.open(ConversationViewModel(c, HARNESS_CID))
    }

    private fun androidx.compose.ui.test.ComposeUiTest.assertNoReply(vm: ConversationViewModel) {
        swipeOn("first", 80f)
        settle()
        assertNull(vm.replyTo.value, "no reply target")
        assertEquals(0, harness.haptics.events.count { it == HapticFeedbackType.GestureThresholdActivate }, "no threshold haptic")
        val actions = bubbleWith("first").fetchSemanticsNode().config.getOrElse(SemanticsActions.CustomActions) { emptyList() }
        assertEquals(emptyList(), actions.filter { it.label == "Reply" }.map { it.label }, "no TalkBack Reply")
        bubbleWith("first").performTouchInput { longClick() }
        waitUntil("selection mode", 5_000) { onAllNodes(hasTestTag(SelectionTags.COUNT)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, onAllNodes(hasContentDescription("Reply")).fetchSemanticsNodes().size, "no Reply in the bar")
    }

    @Test
    fun `no reply in an admins-only group for a member`() = runComposeUiTest {
        val vm = gated(blocked = false)
        setContent { harness.Screen(vm) }
        waitUntil("the admins-only notice", 5_000) {
            onAllNodes(hasText("Only admins can send messages")).fetchSemanticsNodes().isNotEmpty()
        }
        assertNoReply(vm)
    }

    @Test
    fun `no reply in a blocked DM`() = runComposeUiTest {
        val vm = gated(blocked = true)
        setContent { harness.Screen(vm) }
        waitUntil("the Unblock button", 5_000) { onAllNodes(hasText("Unblock")).fetchSemanticsNodes().isNotEmpty() }
        assertNoReply(vm)
    }

    /** Long enough for a reply to have landed, were one made. */
    private fun settle() = runBlocking { delay(300) }
}
