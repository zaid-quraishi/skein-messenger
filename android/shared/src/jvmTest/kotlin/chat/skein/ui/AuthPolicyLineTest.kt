package chat.skein.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.LinkAnnotation
import chat.skein.AppContainer
import chat.skein.platform.TestPlatform
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The sign-in screen's one line — "By continuing, you agree to our Privacy Policy" under "Send
 * code", with "Privacy Policy" carrying a real link rather than being merely coloured to look
 * like one. `AuthScreen` is handed the URL rather than resolving it itself, exactly as
 * [ChatListScreen]'s `policyUrl` is — see `SkeinApp.kt`'s `policyUrl()`, which names the app's
 * language.
 */
@OptIn(ExperimentalTestApi::class)
class AuthPolicyLineTest {

    @Test
    fun `the email step's policy line links Privacy Policy to the given URL`() = runComposeUiTest {
        val url = "https://skein.example/privacy"
        val vm = AuthViewModel(AppContainer(TestPlatform()), deviceName = "jvm-test")

        setContent { AuthScreen(vm, pushToken = null, policyUrl = url) }

        val node = onNodeWithText("By continuing, you agree to our Privacy Policy", substring = true)
        node.assertExists()
        val annotated = node.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val links = annotated.getLinkAnnotations(0, annotated.length).map { it.item }

        assertTrue(
            links.any { it is LinkAnnotation.Url && it.url == url },
            "the \"Privacy Policy\" span must carry a LinkAnnotation.Url equal to the URL AuthScreen was given, got: $links",
        )
    }

    /** The falsifying control: nothing about the line's other words is a link. */
    @Test
    fun `the sentence outside the Privacy Policy span carries no link`() = runComposeUiTest {
        val url = "https://skein.example/privacy"
        val vm = AuthViewModel(AppContainer(TestPlatform()), deviceName = "jvm-test")

        setContent { AuthScreen(vm, pushToken = null, policyUrl = url) }

        val node = onNodeWithText("By continuing, you agree to our Privacy Policy", substring = true)
        val annotated = node.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        val prefixEnd = annotated.text.indexOf("Privacy Policy").let { if (it < 0) 0 else it }

        assertTrue(
            annotated.getLinkAnnotations(0, prefixEnd).isEmpty(),
            "the words before the link span must carry no LinkAnnotation of their own",
        )
    }
}
