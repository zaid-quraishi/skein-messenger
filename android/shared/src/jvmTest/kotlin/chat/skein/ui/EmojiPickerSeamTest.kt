package chat.skein.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import chat.skein.platform.TestPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@OptIn(ExperimentalTestApi::class)
class EmojiPickerSeamTest {

    @Test
    fun `the default picker reports the emoji tapped`() = runComposeUiTest {
        var picked: String? = null
        setContent { Themed { BasicEmojiPickerUi.Picker(onEmoji = { picked = it }, modifier = Modifier) } }

        onNodeWithText("🎉").performClick()

        assertEquals("🎉", picked)
    }

    @Test
    fun `a platform that supplies none gets the default`() {
        assertSame(BasicEmojiPickerUi, TestPlatform().emojiPicker)
    }
}
