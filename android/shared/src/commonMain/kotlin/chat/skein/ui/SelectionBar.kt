package chat.skein.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.skein.resources.Res
import chat.skein.resources.action_delete_for_everyone
import chat.skein.resources.cancel
import chat.skein.resources.cd_clear_selection
import chat.skein.resources.cd_more_options
import chat.skein.resources.cd_selected_count
import chat.skein.resources.delete
import chat.skein.resources.delete_confirm_everyone_body
import chat.skein.resources.delete_confirm_title
import chat.skein.resources.delete_confirm_title_many
import chat.skein.resources.delete_unsent_title
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

internal object SelectionTags {
    const val COUNT = "selectionCount"
}

internal object DeleteConfirmTags {
    const val CONFIRM = "deleteConfirm"
}

/**
 * One action on a [SelectionBar]: an icon in the bar, or a line in its overflow. An overflow
 * line can be shown [enabled] false with a [hint] saying why.
 */
@Immutable
internal data class BarAction(
    val icon: ImageVector,
    val label: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val hint: String? = null,
)

internal object HeaderTags {
    const val HEADER = "screenHeader"
}

internal val HEADER_HEIGHT = 64.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SelectionBar(count: Int, onClose: () -> Unit, actions: List<BarAction>, overflow: List<BarAction>) {
    val said = pluralStringResource(Res.plurals.cd_selected_count, count, count)
    TopAppBar(
        title = { Text("$count", Modifier.testTag(SelectionTags.COUNT).semantics { contentDescription = said }) },
        navigationIcon = {
            IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(Res.string.cd_clear_selection)) }
        },
        actions = {
            actions.forEach { action ->
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                    tooltip = { PlainTooltip { Text(action.label) } },
                    state = rememberTooltipState(),
                ) {
                    IconButton(action.onClick) { Icon(action.icon, action.label) }
                }
            }
            if (overflow.isNotEmpty()) Overflow(overflow)
        },
        // The screen's own Scaffold already pads for the status bar.
        windowInsets = WindowInsets(0),
        expandedHeight = HEADER_HEIGHT,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
    )
}

@Composable
private fun Overflow(overflow: List<BarAction>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Filled.MoreVert, stringResource(Res.string.cd_more_options)) }
        DropdownMenu(open, { open = false }) {
            overflow.forEach { action ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(action.label)
                            action.hint?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    },
                    onClick = {
                        open = false
                        action.onClick()
                    },
                    enabled = action.enabled,
                    leadingIcon = { Icon(action.icon, contentDescription = null) },
                )
            }
        }
    }
}

@Composable
internal fun DeleteConfirmDialog(count: Int, unsent: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    unsent -> stringResource(Res.string.delete_unsent_title)
                    count == 1 -> stringResource(Res.string.delete_confirm_title)
                    else -> pluralStringResource(Res.plurals.delete_confirm_title_many, count, count)
                },
            )
        },
        text = if (unsent) null else ({ Text(stringResource(Res.string.delete_confirm_everyone_body)) }),
        confirmButton = {
            TextButton(onConfirm, Modifier.testTag(DeleteConfirmTags.CONFIRM)) {
                Text(
                    stringResource(if (unsent) Res.string.delete else Res.string.action_delete_for_everyone),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
