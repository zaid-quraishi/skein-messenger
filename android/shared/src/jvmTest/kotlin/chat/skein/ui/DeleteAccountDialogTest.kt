package chat.skein.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.resources.Res
import chat.skein.resources.delete_account_failed
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DeleteAccountDialogTest {

    @Test
    fun `the dismiss guard is a no-op while busy, and runs once when idle`() {
        var calls = 0
        deleteDialogDismissRequest(busy = true) { calls++ }
        assertEquals(0, calls, "an outside tap or the system back gesture must not close a busy dialog")

        deleteDialogDismissRequest(busy = false) { calls++ }
        assertEquals(1, calls, "the SAME gesture must still work once the dialog is idle again")
    }

    @Test
    fun `the dialog dismisses the error on open and again on Cancel`() = runComposeUiTest {
        var dismissCalls = 0
        var cancelCalls = 0

        setContent {
            DeleteAccountDialog(
                username = "asha",
                busy = false,
                error = Res.string.delete_account_failed,
                onConfirm = {},
                onCancel = { cancelCalls++ },
                onDismissError = { dismissCalls++ },
            )
        }

        assertEquals(1, dismissCalls, "a freshly opened dialog must clear a stale error from the LAST attempt")

        onNodeWithText("Cancel").performClick()

        assertEquals(1, cancelCalls, "Cancel must still run its own callback")
        assertEquals(2, dismissCalls, "Cancel must ALSO clear the error, so a reopen after it starts clean")
    }
}
