package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class HeaderFirstFrameComposeTest {

    private val harness = ChatScreenHarness()
    private val screens = TestScreens()

    @AfterTest
    fun close() {
        screens.closeAll()
        harness.booted.forEach { it.appScope.cancel() }
    }

    @Test
    fun `the first frame draws no question mark`() = runComposeUiTest {
        val vm = screens.open(ConversationViewModel(runBlocking { harness.container(emptyList()) }, HARNESS_CID))
        setContent { Themed { ConversationTopBar(vm, ConversationUi(loading = true), onBack = {}, onOpenMembers = {}) } }

        assertEquals(0, onAllNodes(hasText("?"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
