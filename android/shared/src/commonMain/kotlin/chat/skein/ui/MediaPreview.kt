package chat.skein.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.skein.data.AttachmentKind
import chat.skein.data.StagedMedia
import chat.skein.media.MAX_PICK
import chat.skein.resources.Res
import chat.skein.resources.action_discard
import chat.skein.resources.action_play
import chat.skein.resources.cancel
import chat.skein.resources.cd_backspace
import chat.skein.resources.cd_discard_attachment
import chat.skein.resources.cd_emoji
import chat.skein.resources.cd_keyboard
import chat.skein.resources.cd_preview_add
import chat.skein.resources.cd_preview_gif
import chat.skein.resources.cd_preview_photo
import chat.skein.resources.cd_preview_remove
import chat.skein.resources.cd_preview_send_to
import chat.skein.resources.cd_preview_video
import chat.skein.resources.preview_caption_hint
import chat.skein.resources.preview_discard_title
import chat.skein.resources.preview_hd_badge
import coil3.compose.AsyncImage
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** A visual draft opens the full-screen preview; a voice note stays inline. */
internal fun MediaCompose.previewed(): MediaCompose.Draft? = (this as? MediaCompose.Draft)?.takeIf {
    it.staged.kind != AttachmentKind.VOICE
}

/**
 * The full-screen media preview: edge to edge in black over the chat, with the system bars
 * darkened through [ComposerMedia.window]. × discards, asking first when a caption or a second
 * item would be lost; Back follows the same rule.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MediaPreview(
    controller: ComposerMedia,
    draft: MediaCompose.Draft,
    chatName: String,
    canAdd: Boolean,
    onPreviewItemTap: ((DraftItem) -> Unit)? = null,
) {
    val window = controller.window
    DisposableEffect(window) {
        window.setDarkSurround(true)
        onDispose { window.setDarkSurround(false) }
    }
    var asking by remember { mutableStateOf(false) }
    // The composer's panel: the emoji button hides the keyboard, the keyboard button brings it
    // back into the caption, and a tap on the caption closes the panel.
    val focus = remember { FocusRequester() }
    val panel = rememberPanelState(focus)
    val borderless = draft.current.staged.borderless
    LaunchedEffect(borderless) { if (borderless) panel.close() }
    val close = {
        val loses = draft.items.size > 1 || draft.items.any { it.caption.text.isNotEmpty() }
        if (loses) asking = true else controller.discardDraft()
    }
    BackHandler { close() }
    BackHandler(enabled = panel.shown == Panel.Emoji) { panel.close() }

    DarkSurface {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .testTag(PREVIEW_TAG),
        ) {
            // Nothing under the preview takes a touch that lands on it, and it is no button: a
            // layer behind the controls, never their parent, whose consuming would cancel
            // their taps. What is under the preview its owner hides from a screen reader.
            Box(Modifier.matchParentSize().blockTouches())
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                PreviewTopBar(hd = draft.items.any { it.staged.original }, onClose = close)
                Box(
                    Modifier.weight(1f).fillMaxWidth().then(
                        if (onPreviewItemTap != null) Modifier.clickable { onPreviewItemTap(draft.current) } else Modifier,
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    PreviewItem(draft.current.staged)
                    if (draft.replacing) CircularProgressIndicator(Modifier.size(40.dp), color = Color.White)
                }
                if (draft.items.size > 1) PreviewStrip(controller, draft, canAdd)
                MediaNoticeLine(controller, color = PREVIEW_NOTICE, action = Color.White)
                PreviewCaption(controller, draft.current, panel, focus)
                PreviewSendRow(controller, draft, chatName)
                // Where the keyboard would be, below Send: the controls keep their height
                // first.
                PreviewPanel(controller, draft.current, panel)
            }
        }
        if (asking) {
            AlertDialog(
                onDismissRequest = { asking = false },
                title = { Text(pluralStringResource(Res.plurals.preview_discard_title, draft.items.size, draft.items.size)) },
                confirmButton = {
                    TextButton({
                        asking = false
                        controller.discardDraft()
                    }) { Text(stringResource(Res.string.action_discard)) }
                },
                dismissButton = { TextButton({ asking = false }) { Text(stringResource(Res.string.cancel)) } },
            )
        }
    }
}

@Composable
private fun PreviewTopBar(hd: Boolean, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClose) { Icon(Icons.Filled.Close, stringResource(Res.string.cd_discard_attachment), tint = Color.White) }
        Spacer(Modifier.weight(1f))
        if (hd) {
            Text(
                stringResource(Res.string.preview_hd_badge),
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .border(BorderStroke(1.dp, Color.White), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(16.dp))
        }
    }
}

/**
 * The item on screen, through Coil (never the thumbnail cache, which is sized for thumbnails):
 * a still or an animated image fitted whole, a video's poster with its length and ▶, a
 * document's card. A frameless item draws on the black with nothing around it.
 */
@Composable
private fun PreviewItem(staged: StagedMedia) {
    when (staged.kind) {
        AttachmentKind.VIDEO -> Box(contentAlignment = Alignment.Center) {
            staged.thumbPath?.let { poster ->
                AsyncImage(
                    model = poster.toPath(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(Modifier.size(64.dp).background(Color.Black.copy(alpha = SCRIM), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(40.dp))
            }
            Text(
                formatDuration(staged.durationMs),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.BottomStart).padding(16.dp),
            )
        }

        AttachmentKind.IMAGE -> AnimatedOrStill(staged)

        else -> Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Description, null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(staged.filename ?: mediaKindLabel(staged.kind), style = MaterialTheme.typography.titleMedium, maxLines = 2)
                    Text(
                        formatBytes(staged.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * A still, or an animated image playing, fitted whole. Under reduce motion an animated one
 * waits as its still frame with ▶ until tapped, the rule a bubble follows.
 */
@Composable
private fun AnimatedOrStill(staged: StagedMedia) {
    val reduceMotion = rememberReduceMotion()
    var requested by remember(staged.path) { mutableStateOf(false) }
    val still = staged.animated && reduceMotion && !requested
    Box(contentAlignment = Alignment.Center) {
        AsyncImage(
            model = (if (still) staged.thumbPath ?: staged.path else staged.path).toPath(),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
        )
        if (still) {
            Box(
                Modifier.size(64.dp).background(Color.Black.copy(alpha = SCRIM), CircleShape).clickable { requested = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.PlayArrow, stringResource(Res.string.action_play), tint = Color.White, modifier = Modifier.size(40.dp))
            }
        }
    }
}

/**
 * Two or more items: their thumbnails, the one on screen ringed with its ×, and "+" at the
 * end.
 */
@Composable
private fun PreviewStrip(controller: ComposerMedia, draft: MediaCompose.Draft, canAdd: Boolean) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(draft.items, key = { _, item -> item.staged.path }) { i, item ->
            val current = i == draft.index
            // "Photo 2 of 3", selected when it is the one on screen.
            val label = stringResource(stripLabel(item.staged), i + 1, draft.items.size)
            Box(
                Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .then(if (current) Modifier.border(2.dp, MaterialTheme.colorScheme.secondary, RoundedCornerShape(8.dp)) else Modifier)
                    .selectable(selected = current, role = Role.Tab, onClick = { controller.select(i) })
                    .semantics { contentDescription = label },
            ) {
                AsyncImage(
                    model = (item.staged.thumbPath ?: item.staged.path).toPath(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (current) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(22.dp).background(Color.Black.copy(alpha = SCRIM), CircleShape)
                            .clickable(onClickLabel = null, onClick = controller::removeCurrent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            stringResource(Res.string.cd_preview_remove),
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
        if (canAdd && draft.items.size < MAX_PICK) {
            item(key = "add") {
                Box(
                    Modifier.size(56.dp).border(1.dp, Color.White, RoundedCornerShape(8.dp)).clickable(onClick = controller::addVisuals),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Add, stringResource(Res.string.cd_preview_add), tint = Color.White)
                }
            }
        }
    }
}

/**
 * The caption pill: ☺ and the item's own caption field. A frameless item takes no caption.
 */
@Composable
private fun PreviewCaption(controller: ComposerMedia, item: DraftItem, panel: PanelState, focus: FocusRequester) {
    if (item.staged.borderless) return
    val emoji = panel.shown == Panel.Emoji
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).testTag(CAPTION_TAG),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ if (emoji) panel.openKeyboard() else panel.open() }) {
                Icon(
                    if (emoji) Icons.Filled.Keyboard else Icons.Outlined.EmojiEmotions,
                    stringResource(if (emoji) Res.string.cd_keyboard else Res.string.cd_emoji),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            MessageField(
                state = item.caption,
                hint = stringResource(Res.string.preview_caption_hint),
                media = controller,
                modifier = Modifier.weight(1f),
                fieldModifier = Modifier.focusRequester(focus).then(panel.field),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = CAPTION_LINES),
                framed = false,
            )
        }
    }
}

/**
 * The caption's panel at the stored keyboard height, in the slot that follows the keyboard as
 * it goes and comes, as the composer draws it ([PanelSlot]).
 */
@Composable
private fun PreviewPanel(controller: ComposerMedia, item: DraftItem, panel: PanelState) {
    PanelSlot(panel) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag(PANEL_TAG),
        ) {
            controller.emojiPicker.Picker(onEmoji = { insertAtCaret(item.caption, it) }, modifier = Modifier.weight(1f).fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton({ backspaceCluster(item.caption) }) {
                    Icon(
                        Icons.AutoMirrored.Filled.Backspace,
                        stringResource(Res.string.cd_backspace),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** The chat this goes to, and Send, with a count when there are two or more. */
@Composable
private fun PreviewSendRow(controller: ComposerMedia, draft: MediaCompose.Draft, chatName: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = RoundedCornerShape(16.dp), color = Color.White.copy(alpha = CHIP_ALPHA)) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(chatName, color = Color.White, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        Box {
            val sendLabel = stringResource(Res.string.cd_preview_send_to, chatName)
            Box(
                Modifier.size(56.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondary)
                    .clickable(enabled = !draft.replacing, onClickLabel = null, onClick = controller::sendDraft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, sendLabel, tint = MaterialTheme.colorScheme.onSecondary)
            }
            if (draft.items.size > 1) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(22.dp).background(Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${draft.items.size}", color = Color.Black, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

/** A strip thumbnail's name: what the item is, then its place in the draft. */
private fun stripLabel(staged: StagedMedia): StringResource = when {
    staged.kind == AttachmentKind.VIDEO -> Res.string.cd_preview_video
    staged.animated -> Res.string.cd_preview_gif
    else -> Res.string.cd_preview_photo
}

private const val PREVIEW_TAG = "mediaPreview"
private const val CAPTION_TAG = "previewCaption"
private const val PANEL_TAG = "previewPanel"

/**
 * The notice line's colour on the preview's black: Material's error tone for a dark ground.
 */
private val PREVIEW_NOTICE = Color(0xFFFFB4AB)
private const val SCRIM = 0.55f
private const val CHIP_ALPHA = 0.18f
private const val CAPTION_LINES = 4
