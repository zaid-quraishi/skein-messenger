package chat.skein.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color

/**
 * The mark-as-unread dot's fill. Madder when the chat alerts. When it is muted, the muted
 * badge's grey — its TEXT colour, not its fill: the badge is seen by its number, and a dot has
 * none, so the fill left nothing to see. `onSurfaceVariant` is 4.5:1 in light and 5.5:1 in dark
 * (`UnreadDotContrastTest`).
 */
fun unreadDotColor(colors: ColorScheme, muted: Boolean): Color = if (muted) colors.onSurfaceVariant else colors.secondary

enum class MarkAction { MarkUnread, MarkRead }

/**
 * What the chat row draws beside its preview: the unread number, the mark-as-unread dot, or
 * nothing.
 */
sealed interface RowIndicator {
    data class Count(val n: Long) : RowIndicator

    data object Dot : RowIndicator

    data object None : RowIndicator
}

/**
 * A read, unmarked chat offers "Mark as unread"; anything unread or marked offers "Mark as
 * read".
 */
fun markAction(unread: Long, markedUnread: Long): MarkAction =
    if (unread == 0L && markedUnread == 0L) MarkAction.MarkUnread else MarkAction.MarkRead

/** A number wins over the dot. */
fun rowIndicator(unread: Long, markedUnread: Long): RowIndicator = when {
    unread > 0 -> RowIndicator.Count(unread)
    markedUnread == 1L -> RowIndicator.Dot
    else -> RowIndicator.None
}
