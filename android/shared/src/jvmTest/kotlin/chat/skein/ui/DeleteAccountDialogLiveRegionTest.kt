package chat.skein.ui

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.resources.Res
import chat.skein.resources.delete_account_failed
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class DeleteAccountDialogLiveRegionTest {

    private val isPoliteLiveRegion = SemanticsMatcher("has a Polite live region") { node ->
        node.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
    }

    @Test
    fun `the failure sentence is announced as a live region`() = runComposeUiTest {
        setContent {
            DeleteAccountDialog(
                username = "asha",
                busy = false,
                error = Res.string.delete_account_failed,
                onConfirm = {},
                onCancel = {},
                onDismissError = {},
            )
        }

        onNodeWithText("Your account wasn't deleted. Check your connection and try again.")
            .assert(isPoliteLiveRegion)
    }
}
