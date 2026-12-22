package chat.skein.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The emoji picker seam, `Platform.callVideo`'s interface-plus-DI shape: a picker that reports
 * the emoji tapped, whole. The reaction bar's "+" and the composer's emoji panel both draw
 * [Platform.emojiPicker][chat.skein.platform.Platform.emojiPicker].
 */
interface EmojiPickerUi {
    @Composable
    fun Picker(onEmoji: (String) -> Unit, modifier: Modifier)
}

/**
 * The default picker, for the JVM target and tests: a grid of common emoji. Android draws
 * emoji2's `EmojiPickerView` instead, with categories, recents and skin tones.
 */
object BasicEmojiPickerUi : EmojiPickerUi {
    @Composable
    override fun Picker(onEmoji: (String) -> Unit, modifier: Modifier) {
        LazyVerticalGrid(GridCells.Adaptive(44.dp), modifier) {
            items(COMMON_EMOJI) { emoji ->
                Box(Modifier.aspectRatio(1f).clickable { onEmoji(emoji) }, contentAlignment = Alignment.Center) {
                    Text(emoji, fontSize = 26.sp)
                }
            }
        }
    }
}

private val COMMON_EMOJI = listOf(
    "😀", "😃", "😄", "😁", "😆", "😅", "😂", "🤣", "😊", "😇",
    "🙂", "😉", "😍", "🥰", "😘", "😋", "😛", "😜", "🤪", "🤗",
    "🤔", "🤨", "😐", "😏", "😒", "🙄", "😬", "😌", "😔", "😴",
    "😷", "🤒", "🤯", "🥳", "😎", "🤓", "😕", "😟", "😮", "😲",
    "😳", "🥺", "😢", "😭", "😱", "😖", "😤", "😡", "👍", "👎",
    "👏", "🙌", "🙏", "💪", "👋", "❤️", "🔥", "✨", "🎉", "💯",
)
