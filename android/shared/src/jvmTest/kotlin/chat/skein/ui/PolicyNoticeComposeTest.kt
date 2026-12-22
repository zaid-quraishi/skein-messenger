package chat.skein.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [PolicyNotice] on its own: the sentence with its link, a close button, and a polite live
 * region so TalkBack says it appeared. It takes no "shown" callback at all: drawing it records
 * nothing — `ChatListScreenPolicyTest` fences where the record does come from.
 */
@OptIn(ExperimentalTestApi::class)
class PolicyNoticeComposeTest {

    @Test
    fun `it says the policy changed, as a polite live region`() = runComposeUiTest {
        setContent { PolicyNotice(policyUrl = "https://skein.example/privacy?lang=en", onDismiss = {}) }
        waitForIdle()

        onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            useUnmergedTree = true,
        ).assertExists("the notice arrives after a sync, so it must announce itself")
        onNodeWithText("We've updated our Privacy Policy", useUnmergedTree = true).assertExists()
    }

    @Test
    fun `the close button calls onDismiss once`() = runComposeUiTest {
        val dismissed = AtomicInteger(0)
        setContent { PolicyNotice(policyUrl = "https://skein.example/privacy?lang=en", onDismiss = { dismissed.incrementAndGet() }) }
        waitForIdle()

        onNodeWithText("Dismiss").performClick()
        waitForIdle()

        assertEquals(1, dismissed.get())
    }
}
