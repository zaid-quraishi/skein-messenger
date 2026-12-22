package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Poll
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.skein.resources.Res
import chat.skein.resources.attach_camera
import chat.skein.resources.attach_contact
import chat.skein.resources.attach_document
import chat.skein.resources.attach_gallery
import chat.skein.resources.attach_location
import chat.skein.resources.attach_poll
import chat.skein.resources.attach_send_hd
import chat.skein.resources.attach_video
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal object AttachTags {
    /** The HD row, which is the toggle, so its label is the switch's name. */
    const val HD = "attachHd"

    /** The switch drawn in it. */
    const val HD_SWITCH = "attachHdSwitch"
}

/**
 * The paperclip's sheet: seven tiles in a 4-column grid under the "Send in HD" switch. The
 * sheet pads for the navigation bar itself, once, so its last row is never under the gesture
 * bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AttachSheet(
    vm: ConversationViewModel,
    media: MediaCompose,
    originalQuality: Boolean,
    onDismiss: () -> Unit,
    onOpenPoll: () -> Unit,
    onOpenContact: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, contentWindowInsets = { WindowInsets(0) }) {
        AttachSheetContent(vm, media, originalQuality, onDismiss, onOpenPoll, onOpenContact, Modifier.navigationBarsPadding())
    }
}

/**
 * The sheet's body. Each tile closes the sheet first, then acts, as the chips did; every tile
 * is enabled on [MediaCompose.Idle] alone, since a compose in flight owns the composer. HD is
 * the per-send original-quality switch, decided before the pick because the downscale happens
 * inside it, and it still resets after every send and discard.
 */
@Composable
internal fun AttachSheetContent(
    vm: ConversationViewModel,
    media: MediaCompose,
    originalQuality: Boolean,
    onClose: () -> Unit,
    onOpenPoll: () -> Unit,
    onOpenContact: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val idle = media == MediaCompose.Idle
    val tiles = listOf(
        AttachTile(Res.string.attach_document, Icons.Filled.Description, SkeinPalette.Spools[SPOOL_INDIGO]) { vm.attachDocument() },
        AttachTile(Res.string.attach_camera, Icons.Filled.PhotoCamera, SkeinPalette.Spools[SPOOL_MADDER]) { vm.capturePhoto() },
        AttachTile(Res.string.attach_video, Icons.Filled.Videocam, SkeinPalette.Spools[SPOOL_MULBERRY]) { vm.captureVideo() },
        AttachTile(Res.string.attach_gallery, Icons.Filled.Photo, SkeinPalette.Spools[SPOOL_TEAL]) { vm.attachVisuals() },
        AttachTile(Res.string.attach_location, Icons.Filled.LocationOn, SkeinPalette.Spools[SPOOL_SAGE]) { vm.sendLocation() },
        AttachTile(Res.string.attach_contact, Icons.Filled.Person, SkeinPalette.Spools[SPOOL_OCHRE], onOpenContact),
        AttachTile(Res.string.attach_poll, Icons.Filled.Poll, SkeinPalette.Spools[SPOOL_PERIWINKLE], onOpenPoll),
    )
    Column(modifier.fillMaxWidth().padding(bottom = 16.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(originalQuality, enabled = idle, role = Role.Switch, onValueChange = vm::setOriginalQuality)
                .testTag(AttachTags.HD)
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(Res.string.attach_send_hd), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            // Off, the thumb and edge take onSurfaceVariant: the theme's `outline` is the
            // linen hairline, which vanishes on the sheet (WCAG 1.4.11 wants 3:1 for a
            // control).
            Switch(
                checked = originalQuality,
                // The row toggles; a switch with its own handler would be a second, unnamed
                // control.
                onCheckedChange = null,
                enabled = idle,
                colors = SwitchDefaults.colors(
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
                modifier = Modifier.testTag(AttachTags.HD_SWITCH),
            )
        }
        tiles.chunked(COLUMNS).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { tile ->
                    TileButton(tile, enabled = idle, modifier = Modifier.weight(1f)) {
                        onClose()
                        tile.onClick()
                    }
                }
                repeat(COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** One tile: its label, glyph, spool colour, and what it does. */
internal class AttachTile(val label: StringResource, val icon: ImageVector, val color: Color, val onClick: () -> Unit)

/**
 * A 56dp circle in a brand spool colour, a white glyph, and the label under it, on one line.
 */
@Composable
private fun TileButton(tile: AttachTile, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val label = stringResource(tile.label)
    Column(
        modifier
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(56.dp).background(tile.color, CircleShape), contentAlignment = Alignment.Center) {
            Icon(tile.icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private const val COLUMNS = 4
private const val DISABLED_ALPHA = 0.38f

// The spool rack's indices (SkeinPalette.Spools).
private const val SPOOL_INDIGO = 0
private const val SPOOL_MADDER = 1
private const val SPOOL_SAGE = 2
private const val SPOOL_OCHRE = 3
private const val SPOOL_MULBERRY = 4
private const val SPOOL_TEAL = 5
private const val SPOOL_PERIWINKLE = 7
