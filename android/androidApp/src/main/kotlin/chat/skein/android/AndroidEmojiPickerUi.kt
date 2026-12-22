package chat.skein.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.emoji2.emojipicker.EmojiPickerView
import chat.skein.ui.EmojiPickerUi

/**
 * The platform emoji picker: emoji2's `EmojiPickerView`, with its categories, recents and skin
 * tones, in an [AndroidView]. It reports `EmojiViewItem.emoji`, the whole cluster, skin tone
 * included.
 */
object AndroidEmojiPickerUi : EmojiPickerUi {
    @Composable
    override fun Picker(onEmoji: (String) -> Unit, modifier: Modifier) {
        val report by rememberUpdatedState(onEmoji)
        AndroidView(
            factory = { context -> EmojiPickerView(context).apply { setOnEmojiPickedListener { report(it.emoji) } } },
            modifier = modifier,
        )
    }
}
