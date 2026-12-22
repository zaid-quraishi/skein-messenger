package chat.skein.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MarkChatRead
import androidx.compose.material.icons.filled.MarkChatUnread
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.skein.db.ChatList
import chat.skein.db.Folder
import chat.skein.platform.muteUntil
import chat.skein.resources.Res
import chat.skein.resources.action_archive
import chat.skein.resources.action_lock_chat
import chat.skein.resources.action_mark_read
import chat.skein.resources.action_mark_unread
import chat.skein.resources.action_move_to_folder
import chat.skein.resources.action_mute
import chat.skein.resources.action_pin
import chat.skein.resources.action_unarchive
import chat.skein.resources.action_unlock_chat
import chat.skein.resources.action_unmute
import chat.skein.resources.action_unpin
import chat.skein.resources.cancel
import chat.skein.resources.folder_none
import chat.skein.resources.locked_chats_unavailable
import chat.skein.resources.ok
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

/**
 * What the chat list's selection bar offers for [selected]: Unpin when every one is pinned,
 * Unmute when every one is muted, and Mark as read when any is unread or marked unread.
 */
internal data class ChatSelectionOffer(val unpin: Boolean, val unmute: Boolean, val markRead: Boolean)

internal fun chatSelectionOffer(selected: List<ChatList>, ui: ChatListUi): ChatSelectionOffer = ChatSelectionOffer(
    unpin = selected.isNotEmpty() && selected.all { it.pinned > 0 },
    unmute = selected.isNotEmpty() && selected.all { ui.muted(it) },
    markRead = selected.any { markAction(it.unread, it.marked_unread) == MarkAction.MarkRead },
)

/**
 * @param archived the Archived tab, where Archive reads Unarchive.
 * @param locked the Locked chats destination, where Lock chat reads Unlock chat.
 */
@Composable
internal fun ChatSelectionBar(
    vm: ChatListViewModel,
    ui: ChatListUi,
    selected: List<ChatList>,
    archived: Boolean,
    locked: Boolean,
    archiveWithUndo: (List<String>, Boolean) -> Unit,
) {
    val offer = chatSelectionOffer(selected, ui)
    var muting by remember { mutableStateOf(false) }
    var filing by remember { mutableStateOf(false) }
    val pin = BarAction(
        if (offer.unpin) Icons.Outlined.PushPin else Icons.Filled.PushPin,
        stringResource(if (offer.unpin) Res.string.action_unpin else Res.string.action_pin),
        { vm.pinSelected(selected) },
    )
    val mute = BarAction(
        if (offer.unmute) Icons.Filled.Notifications else Icons.Filled.NotificationsOff,
        stringResource(if (offer.unmute) Res.string.action_unmute else Res.string.action_mute),
        { if (offer.unmute) vm.muteSelected(null) else muting = true },
    )
    val archive = BarAction(
        if (archived) Icons.Filled.Unarchive else Icons.Filled.Archive,
        stringResource(if (archived) Res.string.action_unarchive else Res.string.action_archive),
        {
            // The ids at the tap: the selection ends with it.
            val ids = selected.map { it.id }
            vm.clearSelection()
            archiveWithUndo(ids, !archived)
        },
    )
    val mark = BarAction(
        if (offer.markRead) Icons.Filled.MarkChatRead else Icons.Filled.MarkChatUnread,
        stringResource(if (offer.markRead) Res.string.action_mark_read else Res.string.action_mark_unread),
        { vm.markSelected(read = offer.markRead) },
    )
    val move = BarAction(Icons.AutoMirrored.Filled.DriveFileMove, stringResource(Res.string.action_move_to_folder), { filing = true })
    val lock = selected.singleOrNull()?.let { chat ->
        BarAction(
            if (locked) Icons.Filled.LockOpen else Icons.Filled.Lock,
            stringResource(if (locked) Res.string.action_unlock_chat else Res.string.action_lock_chat),
            { vm.lockSelected(chat.id, !locked) },
            enabled = vm.lockAvailable,
            hint = if (vm.lockAvailable) null else stringResource(Res.string.locked_chats_unavailable),
        )
    }
    SelectionBar(selected.size, vm::clearSelection, listOf(pin, mute, archive), listOfNotNull(mark, move, lock))
    if (muting) {
        MuteDialog(
            onDismiss = { muting = false },
            onMute = { choice ->
                muting = false
                vm.muteSelected(muteUntil(choice, Clock.System.now().toEpochMilliseconds()))
            },
        )
    }
    if (filing) {
        val folders = selected.map { it.folder_id }.distinct()
        FolderPickerDialog(ui.folders, current = folders.singleOrNull(), shared = folders.size == 1, onDismiss = {
            filing = false
        }) { folderId ->
            filing = false
            vm.moveSelected(folderId)
        }
    }
}

/**
 * Move to folder for a selection: None and the local folders as radio rows, the current one
 * checked when every selected chat shares it ([shared]), applied to each on OK. Chats in
 * different folders check no row and leave OK off until one is picked: "in None" and "in
 * different folders" were one null, and OK unfiled them all. It replaced a dropdown anchored
 * to the row, which the row's menus leaving took away.
 */
@Composable
internal fun FolderPickerDialog(
    folders: List<Folder>,
    current: String?,
    shared: Boolean = true,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
    var choice by remember { mutableStateOf(current) }
    var chosen by remember { mutableStateOf(shared) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.action_move_to_folder)) },
        text = {
            Column {
                FolderChoice(stringResource(Res.string.folder_none), chosen && choice == null) {
                    choice = null
                    chosen = true
                }
                folders.forEach { folder ->
                    FolderChoice(folder.name, chosen && choice == folder.id) {
                        choice = folder.id
                        chosen = true
                    }
                }
            }
        },
        confirmButton = { TextButton({ onPick(choice) }, enabled = chosen) { Text(stringResource(Res.string.ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
private fun FolderChoice(name: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Text(name)
    }
}

/** The 20dp check a selected chat's avatar wears at its bottom end, ringed in the page. */
@Composable
internal fun SelectedCheck(modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondary,
        contentColor = MaterialTheme.colorScheme.onSecondary,
        border = BorderStroke(2.dp, MaterialTheme.colorScheme.background),
        modifier = modifier.size(20.dp).testTag(ChatSelectionTags.CHECK),
    ) {
        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.padding(3.dp))
    }
}

internal object ChatSelectionTags {
    const val CHECK = "chatSelectedCheck"
}
