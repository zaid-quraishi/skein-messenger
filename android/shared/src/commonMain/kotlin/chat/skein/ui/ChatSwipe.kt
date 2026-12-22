package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.MarkChatRead
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.skein.resources.Res
import chat.skein.resources.action_archive
import chat.skein.resources.action_mark_read
import chat.skein.resources.action_mark_unread
import chat.skein.resources.action_unarchive
import chat.skein.resources.action_undo
import chat.skein.resources.chat_archived
import chat.skein.resources.chat_unarchived
import chat.skein.resources.chats_archived
import chat.skein.resources.chats_unarchived
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.stringResource

/**
 * Swipe actions on a chat row: a swipe towards the start archives the chat ([archived]:
 * unarchives it), and a swipe towards the end marks it read when [markRead], otherwise unread.
 * Material's `SwipeToDismissBox`, both ways mirrored in RTL by the component, past half the
 * width or on a fling; crossing half fires one `GestureThresholdActivate`. The row always
 * springs back once the action has run: an archived chat leaves the list because the query
 * stops listing it, never because the gesture removed a row the data still holds.
 */
@Composable
internal fun ChatSwipe(
    enabled: Boolean,
    archived: Boolean,
    markRead: Boolean,
    onArchive: () -> Unit,
    onMark: () -> Unit,
    content: @Composable (actions: Modifier) -> Unit,
) {
    val state = rememberSwipeToDismissBoxState(positionalThreshold = { it * THRESHOLD })
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(state) {
        snapshotFlow { state.targetValue }.collect {
            if (it != SwipeToDismissBoxValue.Settled) haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        }
    }
    // One lambda for the row's life: the box relaunches its dismiss effect when `onDismiss`
    // changes, and the action it runs recomposes the row, which would run it again (and
    // again).
    val archive by rememberUpdatedState(onArchive)
    val mark by rememberUpdatedState(onMark)
    val dismissed: (SwipeToDismissBoxValue) -> Unit = remember(state, scope) {
        { direction ->
            when (direction) {
                SwipeToDismissBoxValue.EndToStart -> archive()
                SwipeToDismissBoxValue.StartToEnd -> mark()
                SwipeToDismissBoxValue.Settled -> Unit
            }
            scope.launch { state.reset() }
        }
    }
    val archiveLabel = stringResource(if (archived) Res.string.action_unarchive else Res.string.action_archive)
    val markLabel = stringResource(if (markRead) Res.string.action_mark_read else Res.string.action_mark_unread)
    val actions = if (enabled) {
        Modifier.semantics {
            customActions = listOf(
                CustomAccessibilityAction(archiveLabel) {
                    archive()
                    true
                },
                CustomAccessibilityAction(markLabel) {
                    mark()
                    true
                },
            )
        }
    } else {
        Modifier
    }
    SwipeToDismissBox(
        state = state,
        backgroundContent = { SwipeBackground(state.dismissDirection, archived, markRead, archiveLabel, markLabel) },
        gesturesEnabled = enabled,
        onDismiss = dismissed,
    ) { content(actions) }
}

/**
 * What a swipe uncovers: Archive in `secondary` at the end, Mark as read or unread in
 * `primary` at the start.
 */
@Composable
private fun SwipeBackground(
    direction: SwipeToDismissBoxValue,
    archived: Boolean,
    markRead: Boolean,
    archiveLabel: String,
    markLabel: String,
) {
    if (direction == SwipeToDismissBoxValue.Settled) return
    val archive = direction == SwipeToDismissBoxValue.EndToStart
    val fill = if (archive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
    val ink = if (archive) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onPrimary
    val icon = when {
        archive -> if (archived) Icons.Filled.Unarchive else Icons.Filled.Archive
        markRead -> Icons.Filled.MarkChatRead
        else -> Icons.Filled.MarkChatUnread
    }
    Row(
        Modifier.fillMaxSize().background(fill).padding(horizontal = 24.dp),
        horizontalArrangement = if (archive) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = ink)
        Spacer(Modifier.width(8.dp))
        Text(if (archive) archiveLabel else markLabel, color = ink, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * Archives or unarchives [cids] and says so in [snackbar] with Undo, which puts back the chats
 * the gesture changed and only those: the swipe's one chat, or the selection bar's, "2 chats
 * archived". The words count the chats that changed, not the ids given: in Locked chats an
 * already archived chat is not archived again, and when nothing changed nothing is said, with
 * no Undo that would do nothing. The ids are the caller's, taken at the tap, so the selection
 * ending does not change them. A newer one replaces a snackbar still showing.
 */
@Composable
internal fun rememberArchiveWithUndo(vm: ChatListViewModel, snackbar: SnackbarHostState): (cids: List<String>, archive: Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    val archivedText = stringResource(Res.string.chat_archived)
    val unarchivedText = stringResource(Res.string.chat_unarchived)
    val undo = stringResource(Res.string.action_undo)
    return remember(vm, snackbar, archivedText, unarchivedText, undo) {
        { cids, archive ->
            scope.launch {
                val changed = vm.setArchivedChanged(cids, archive)
                if (changed.isEmpty()) return@launch
                snackbar.currentSnackbarData?.dismiss()
                val said = when {
                    changed.size == 1 -> if (archive) archivedText else unarchivedText
                    archive -> getPluralString(Res.plurals.chats_archived, changed.size, changed.size)
                    else -> getPluralString(Res.plurals.chats_unarchived, changed.size, changed.size)
                }
                val answer = snackbar.showSnackbar(said, undo, duration = SnackbarDuration.Long)
                if (answer == SnackbarResult.ActionPerformed) changed.forEach { vm.setArchived(it, !archive) }
            }
        }
    }
}

private const val THRESHOLD = 0.5f
