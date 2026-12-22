package chat.skein.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatStrikethrough
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import chat.skein.data.AttachmentKind
import chat.skein.data.DraftSync
import chat.skein.data.StagedMedia
import chat.skein.format.Markdown
import chat.skein.media.StagingResult
import chat.skein.resources.*
import chat.skein.resources.Res
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.drop
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Decode edge for sticker bitmaps: 512-source drawn at ≤160dp, 512 is already right. */
internal const val STICKER_EDGE_PX = 512

/** A covered field's input: whatever the keyboard sends is reverted. */
private object RejectInput : InputTransformation {
    override fun TextFieldBuffer.transformInput() = revertAllChanges()
}

/**
 * `Modifier.contentReceiver`'s whole listener for every [MessageField]:
 * [ComposerMedia.claimInsert] picks the first image or video out by declared type, and
 * [ComposerMedia.onInserted] decides what to do with it — stage, replace, or drop with the
 * app's own line. What is left (text, or content with no media at all) goes back to the field,
 * so unroutable content is refused and text still arrives.
 */
@OptIn(ExperimentalFoundationApi::class)
private fun handleInsertedContent(
    media: ComposerMedia,
    content: androidx.compose.foundation.content.TransferableContent,
): androidx.compose.foundation.content.TransferableContent? {
    val claimed = media.claimInsert(content)
    claimed.items.firstOrNull()?.let(media::onInserted)
    return claimed.remaining
}

/**
 * The one field where a message is typed: the main composer, the preview's caption, the thread
 * composer and the edit field. A state-based [BasicTextField], because
 * `Modifier.contentReceiver` binds only to one, with the receiver attached for the field's
 * whole life, never toggled by state: the keyboard reads what a field accepts once, when it
 * connects, so a receiver that came and went with the state (a request answered, a preview
 * opened) was never seen. What happens to an item is decided by [media] when it arrives
 * ([handleInsertedContent]). The only condition is the platform's constant
 * [ComposerMedia.receivesContent] (true on Android). `MessageFieldFenceTest` keeps these four
 * surfaces on this field.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageField(
    state: TextFieldState,
    hint: String,
    media: ComposerMedia,
    modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
    /** False inside the composer's pill, which is the field's frame there. */
    framed: Boolean = true,
    /**
     * False while a cover hides the field: every keystroke, paste and commit is reverted,
     * while the focus, and with it a held finger's keyboard, stays.
     */
    acceptsInput: Boolean = true,
) {
    val window = LocalWindowInfo.current
    val focusManager = LocalFocusManager.current
    var hasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(window, focusManager) {
        // Changes only: a field composed while a menu holds the window's focus, and focused
        // then for Edit, must keep that focus; only a loss after it was focused lets go.
        snapshotFlow { window.isWindowFocused }.drop(1).collect { focused -> if (!focused && hasFocus) focusManager.clearFocus() }
    }
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (framed) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
        modifier = modifier,
    ) {
        BasicTextField(
            state = state,
            inputTransformation = if (acceptsInput) null else RejectInput,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            lineLimits = lineLimits,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp)
                .onFocusChanged { hasFocus = it.isFocused }
                .then(fieldModifier)
                .let { if (media.receivesContent) it.contentReceiver { content -> handleInsertedContent(media, content) } else it },
            decorator = TextFieldDecorator { inner ->
                Box {
                    if (state.text.isEmpty()) {
                        Text(hint, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    inner()
                }
            },
        )
    }
}

/**
 * The composer: a pill holding the emoji toggle, the field, the paperclip and the camera, and a
 * 48dp round button beside it that is Send, the mic, ✓ or a disabled Send ([composerMode]).
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun ComposerBar(
    vm: ConversationViewModel,
    onComposerFocus: (Boolean) -> Unit,
    media: MediaCompose,
    originalQuality: Boolean,
    attachments: Boolean,
    onSent: () -> Unit,
    onOpenAcknowledgements: (() -> Unit)? = null,
    focus: FocusRequester = remember { FocusRequester() },
) {
    var attachOpen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<ComposerSheet?>(null) }
    val panel = rememberPanelState(focus)
    val voice = rememberVoiceControl(vm)
    val gesture by vm.composerMedia.voice.collectAsState()
    val recording = gesture.phase == VoicePhase.Held || gesture.phase == VoicePhase.Locked
    // The held offset goes once the hold is over by any path (a lock, an interruption, a
    // close).
    LaunchedEffect(gesture.phase) { if (gesture.phase != VoicePhase.Held) voice.rest() }
    val editing by vm.editing.collectAsState()
    val field = if (editing != null) vm.editComposer else vm.composer
    val draftOwnsRow = media.isVoiceDraft() && editing == null && field.text.isBlank()
    val focusManager = LocalFocusManager.current
    LaunchedEffect(draftOwnsRow) {
        if (draftOwnsRow) {
            focusManager.clearFocus()
            panel.close()
        }
    }
    LaunchedEffect(gesture.phase) {
        if (gesture.phase == VoicePhase.Locked) {
            focusManager.clearFocus()
            panel.close()
        }
    }
    val chrome = vm.composerMedia.window
    DisposableEffect(recording) {
        if (recording) chrome.keepScreenOn(true)
        onDispose { if (recording) chrome.keepScreenOn(false) }
    }
    val replyTo by vm.replyTo.collectAsState()
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    val noteOwnsRow by rememberUpdatedState(draftOwnsRow)
    LaunchedEffect(replyTo, editing) {
        if ((replyTo != null || editing != null) && !noteOwnsRow) focusWithKeyboard(focus, keyboard, window)
    }

    ComposerSheets(vm, sheet, onClose = { sheet = null })
    LocationConfirm(vm)

    // The location refusal, the composer's one status line for it: a silent no-op would teach
    // the user the button is broken.
    val locationRefused by vm.locationRefused.collectAsState()
    if (locationRefused) {
        Text(
            stringResource(Res.string.location_refused),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
    }

    MentionRow(vm)
    FormatBar(field)

    if (attachOpen && attachments) {
        AttachSheet(
            vm = vm,
            media = media,
            originalQuality = originalQuality,
            onDismiss = { attachOpen = false },
            onOpenPoll = { sheet = ComposerSheet.Poll },
            onOpenContact = { sheet = ComposerSheet.Contact },
        )
    }
    BackHandler(enabled = editing != null) { vm.cancelEdit() }
    LaunchedEffect(editing != null) { if (editing != null) onComposerFocus(false) }
    BackHandler(enabled = panel.shown == Panel.Emoji) { panel.close() }
    BackHandler(enabled = recording) { vm.cancelRecording() }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        ComposerPill(
            vm = vm,
            editing = editing,
            attachments = attachments,
            focus = focus,
            onComposerFocus = onComposerFocus,
            actions = PillActions(panel = panel, onAttach = { attachOpen = true }),
            cover = when {
                recording -> { m -> RecordingBar(voice, gesture, vm::monotonicNow, m) }
                draftOwnsRow -> { m -> VoiceDraftBar(media as MediaCompose.Draft, vm.composerMedia, m) }
                else -> null
            },
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(6.dp))
        ComposerButton(
            mode = composerMode(field.text.isNotBlank(), editing != null, attachments, voiceDraft = media.isVoiceDraft()),
            actions = ButtonActions(
                onSend = {
                    // The line leaves the field at the tap: a field cleared only once the send
                    // had committed let the draft's quiet-period save land after the clear, and
                    // the seed put the sent line back.
                    val line = vm.composer.text.toString()
                    vm.composer.clearText()
                    vm.send(line, onFailed = { if (vm.composer.text.isEmpty()) vm.composer.setTextAndPlaceCursorAtEnd(line) }) { onSent() }
                },
                onSchedule = vm::openScheduleSheet,
                onConfirm = { vm.applyEdit(vm.editComposer.text.toString()) },
                onSendVoice = vm::sendDraft,
            ),
            voice = voice,
            gesture = gesture,
            now = vm::monotonicNow,
        )
    }
    PanelSlot(panel) {
        ComposerPanel(
            vm,
            field,
            panel.height,
            onSearchGifs = panel::openKeyboard,
            onOpenAcknowledgements = onOpenAcknowledgements,
            media = attachments && editing == null,
        )
    }
}

/**
 * What the pill's buttons open: the emoji panel (or the keyboard back), and the attach
 * options.
 */
private data class PillActions(val panel: PanelState, val onAttach: () -> Unit)

/**
 * The pill: the reply or "Editing" block on top, then the emoji toggle, the field, the
 * paperclip and the camera. The camera hides while the field has text, and both attach buttons
 * hide in a request and during an edit (an edit carries no media).
 */
@Composable
private fun ComposerPill(
    vm: ConversationViewModel,
    editing: Bubble?,
    attachments: Boolean,
    focus: FocusRequester,
    onComposerFocus: (Boolean) -> Unit,
    actions: PillActions,
    cover: (@Composable (Modifier) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val replyTo by vm.replyTo.collectAsState()
    val block = editing != null || replyTo != null
    val shape = if (block) RoundedCornerShape(16.dp, 16.dp, 24.dp, 24.dp) else RoundedCornerShape(24.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (isSystemInDarkTheme()) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.testTag(ComposerTags.PILL),
    ) {
        Column {
            PillBlock(vm, editing, replyTo)
            Box {
                FieldRow(vm, editing, attachments, focus, onComposerFocus, actions, covered = cover != null)
                if (cover != null) {
                    Box(Modifier.matchParentSize().blockTouches())
                    cover(Modifier.matchParentSize())
                }
            }
        }
    }
}

/** The pill's field row: the emoji toggle, the field, the paperclip and the camera. */
@Composable
private fun FieldRow(
    vm: ConversationViewModel,
    editing: Bubble?,
    attachments: Boolean,
    focus: FocusRequester,
    onComposerFocus: (Boolean) -> Unit,
    actions: PillActions,
    covered: Boolean,
) {
    Row(
        if (covered) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (actions.panel.shown == Panel.Emoji) {
            IconButton(actions.panel::openKeyboard) {
                Icon(
                    Icons.Filled.Keyboard,
                    stringResource(Res.string.cd_keyboard),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            IconButton(actions.panel::open) {
                Icon(
                    Icons.Outlined.EmojiEmotions,
                    stringResource(Res.string.cd_emoji),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (editing != null) {
            MessageField(
                state = vm.editComposer,
                hint = stringResource(Res.string.placeholder_edit_message),
                // Editing: the controller takes a keyboard item and drops it with NotInEdit.
                media = vm.composerMedia,
                acceptsInput = !covered,
                modifier = Modifier.weight(1f),
                fieldModifier = Modifier.focusRequester(focus).then(actions.panel.field),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = COMPOSER_LINES),
                framed = false,
            )
        } else {
            MessageField(
                state = vm.composer,
                hint = stringResource(Res.string.composer_hint),
                media = vm.composerMedia,
                acceptsInput = !covered,
                modifier = Modifier.weight(1f),
                // The other half of `DraftSync.decide`, registered on the FIELD because it is
                // the only place that knows; see [DraftEffects].
                fieldModifier = Modifier.focusRequester(focus).onFocusChanged {
                    onComposerFocus(it.isFocused)
                }.then(actions.panel.field),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = COMPOSER_LINES),
                framed = false,
            )
        }
        if (attachments && editing == null) {
            IconButton(actions.onAttach) {
                Icon(
                    Icons.Filled.AttachFile,
                    stringResource(Res.string.cd_attach_file),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (vm.composer.text.isBlank()) {
                IconButton(vm::capturePhoto) {
                    Icon(
                        Icons.Outlined.PhotoCamera,
                        stringResource(Res.string.cd_camera),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceDraftBar(draft: MediaCompose.Draft, controller: ComposerMedia, modifier: Modifier) {
    Row(modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(controller::discardDraft) {
            Icon(Icons.Outlined.Delete, stringResource(Res.string.cd_discard_attachment), tint = MaterialTheme.colorScheme.error)
        }
        Text(mediaKindLabel(draft.staged.kind, draft.staged.animated, draft.staged.borderless), style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        Text(
            draft.staged.durationMs?.let(::recordingTime) ?: formatBytes(draft.staged.size),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The block atop the pill: the edit's "Editing" block, else the reply's quote. */
@Composable
private fun PillBlock(vm: ConversationViewModel, editing: Bubble?, replyTo: BubbleQuote?) {
    val blockModifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp, top = 6.dp)
    val quote = editing?.asQuote() ?: replyTo ?: return
    val label = if (editing != null) stringResource(Res.string.editing_label) else null
    QuoteBlock(quote = quote, onClick = null, inBubble = false, modifier = blockModifier, label = label) {
        IconButton(if (editing != null) vm::cancelEdit else vm::clearReply) {
            Icon(
                Icons.Filled.Close,
                contentDescription = stringResource(if (editing != null) Res.string.cd_cancel_edit else Res.string.cd_cancel_reply),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** What the round button's taps do, by mode. */
private data class ButtonActions(
    val onSend: () -> Unit,
    val onSchedule: () -> Unit,
    val onConfirm: () -> Unit,
    val onSendVoice: () -> Unit,
)

/**
 * The round button: Send (a long-press schedules), the mic, ✓ while editing, or a disabled Send
 * in a request. The glyphs cross-fade with a scale over 150ms.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ComposerButton(mode: ComposerMode, actions: ButtonActions, voice: VoiceControl, gesture: VoiceGesture, now: () -> Long) {
    val locked = gesture.phase == VoicePhase.Locked
    val held = gesture.phase == VoicePhase.Held
    val shown = if (locked) ComposerMode.SendVoice else mode
    val enabled = shown != ComposerMode.SendDisabled
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val micLabel = stringResource(Res.string.cd_record_voice)
    val scale by animateFloatAsState(if (held) HELD_MIC_SCALE else 1f, label = "micScale")
    // An unbounded ripple of the circle's radius, IconButton's pattern: a bounded one fills
    // the 48dp square, since the circle's clip comes after the input on purpose, and the
    // corners turned grey on a press.
    val press = ripple(bounded = false, radius = BUTTON_RADIUS)
    val input = when {
        locked -> Modifier.clickable(interactionSource = null, indication = press) { voice.on(VoiceEvent.Send) }

        mode == ComposerMode.Mic -> Modifier.voiceGesture(voice, rtl, now, micLabel)

        else -> Modifier.combinedClickable(
            interactionSource = null,
            indication = press,
            enabled = enabled,
            onClick = {
                when (mode) {
                    ComposerMode.Send -> actions.onSend()
                    ComposerMode.Confirm -> actions.onConfirm()
                    ComposerMode.SendVoice -> actions.onSendVoice()
                    ComposerMode.Mic, ComposerMode.SendDisabled -> Unit
                }
            },
            onLongClick = if (mode == ComposerMode.Send) actions.onSchedule else null,
        )
    }
    Box(contentAlignment = Alignment.Center) {
        if (held) VoiceLockPill({ voice.dy }, Modifier.floatAbove(LOCK_PILL_RISE))
        Box(
            Modifier
                .size(48.dp)
                // The input before the layer: the finger is read where the button rests, not
                // in the grown, sliding layer that follows it.
                .then(input)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    // Read here, in the layer, so a held slide redraws the button only.
                    val slide = if (held) voice.dx else 0f
                    translationX = (if (rtl) -slide else slide).dp.toPx()
                }
                .clip(CircleShape)
                .background(if (enabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) { ComposerButtonGlyph(shown, enabled) }
    }
}

/** Half the round button's 48dp: its press ripple stays inside the circle. */
private val BUTTON_RADIUS = 24.dp

/**
 * Places its content centred [rise] above the parent's centre, taking no room in the layout.
 */
private fun Modifier.floatAbove(rise: Dp): Modifier = layout { measurable, _ ->
    val placeable = measurable.measure(Constraints())
    layout(0, 0) { placeable.place(-placeable.width / 2, -rise.roundToPx() - placeable.height / 2) }
}

@Composable
private fun ComposerButtonGlyph(shown: ComposerMode, enabled: Boolean) {
    AnimatedContent(
        shown,
        transitionSpec = {
            (fadeIn(tween(BUTTON_MS)) + scaleIn(tween(BUTTON_MS), BUTTON_SCALE)) togetherWith
                (fadeOut(tween(BUTTON_MS)) + scaleOut(tween(BUTTON_MS), BUTTON_SCALE))
        },
        label = "composerButton",
    ) { glyph ->
        val (icon, label) = when (glyph) {
            ComposerMode.Send, ComposerMode.SendDisabled -> Icons.AutoMirrored.Filled.Send to Res.string.cd_send_hold_to_schedule
            ComposerMode.SendVoice -> Icons.AutoMirrored.Filled.Send to Res.string.cd_voice_send
            ComposerMode.Mic -> Icons.Filled.Mic to Res.string.cd_record_voice
            ComposerMode.Confirm -> Icons.Filled.Check to Res.string.cd_save_edit
        }
        Icon(
            icon,
            contentDescription = stringResource(label),
            tint = if (enabled) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * The sheets the attach options open, held by the composer so they outlive the options.
 */
private enum class ComposerSheet { Contact, Poll }

@Composable
private fun ComposerSheets(vm: ConversationViewModel, sheet: ComposerSheet?, onClose: () -> Unit) {
    when (sheet) {
        ComposerSheet.Contact -> {
            val candidates by vm.contactCandidates.collectAsState()
            ContactPicker(
                candidates = candidates,
                onDismiss = onClose,
                onPick = { user ->
                    onClose()
                    vm.sendContact(user.id, user.username, user.display_name)
                },
            )
        }

        ComposerSheet.Poll -> PollComposer(
            onDismiss = onClose,
            onSend = { question, options, multi ->
                onClose()
                vm.sendPoll(question, options, multi)
            },
        )

        null -> Unit
    }
}

@Composable
private fun LocationConfirm(vm: ConversationViewModel) {
    val spot by vm.locationToSend.collectAsState()
    val (lat, lng) = spot ?: return
    AlertDialog(
        onDismissRequest = vm::cancelLocation,
        title = { Text(stringResource(Res.string.location_confirm_title)) },
        text = {
            Column {
                Text("📍 ${formatCoordinate(lat, lng)}", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(4.dp))
                Text(stringResource(Res.string.location_confirm_note), style = MaterialTheme.typography.bodyMedium)
                TextButton({ vm.openLocation(BubbleLocation(lat, lng, null)) }) { Text(stringResource(Res.string.location_confirm_map)) }
            }
        },
        confirmButton = {
            TextButton(vm::confirmLocation) { Text(stringResource(Res.string.action_send)) }
        },
        dismissButton = { TextButton(vm::cancelLocation) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * The composer's line while something stages, in place of a bare spinner: a thin progress bar
 * and, for a pick of two or more, "Preparing N of M…".
 */
@Composable
internal fun StagingRow(staging: MediaCompose.Staging) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (staging.total > 1) {
            Text(
                stringResource(Res.string.preview_preparing, staging.done, staging.total),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/**
 * A layer that takes every touch, so nothing reaches what is under it, and says nothing to a
 * screen reader: no semantics at all, where a do-nothing `clickable` is an unnamed button that
 * also merges the texts beneath it.
 */
internal fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent().changes.forEach { it.consume() }
    }
}

/** A kept recording waits: the round button sends it instead of offering the mic. */
private fun MediaCompose.isVoiceDraft(): Boolean = this is MediaCompose.Draft && staged.kind == AttachmentKind.VOICE

private const val COMPOSER_LINES = 6
private const val BUTTON_MS = 150
private const val BUTTON_SCALE = 0.8f

private const val HELD_MIC_SCALE = 1.6f
private val LOCK_PILL_RISE = 72.dp

/**
 * The @-autocomplete, extracted from [ComposerBar] with its match rule.
 *
 * Armed only while the TRAILING token is an @-run, and position is the whole rule: "email me @
 * home" mid-sentence is prose, while a trailing "@as" is someone mid-handle. Tapping a chip
 * replaces that token and re-arms nothing, because the trailing space ends the run.
 */
@Composable
private fun MentionRow(vm: ConversationViewModel) {
    val mentionables by vm.mentionables.collectAsState()
    val text = vm.composer.text.toString()
    val mentionPrefix = text.substringAfterLast(' ').takeIf { it.startsWith("@") }?.drop(1)
    val mentionMatches = if (mentionPrefix != null && mentionables.isNotEmpty()) {
        mentionables.filter { (username, name) ->
            username.startsWith(mentionPrefix, ignoreCase = true) ||
                name.startsWith(mentionPrefix, ignoreCase = true)
        }.take(MENTION_CHIP_LIMIT)
    } else {
        emptyList()
    }
    if (mentionMatches.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        mentionMatches.forEach { (username, name) ->
            AttachChip(name, enabled = true) {
                vm.composer.setTextAndPlaceCursorAtEnd(mentionCompletion(text, username))
            }
        }
    }
}

/**
 * The format bar: B, I, S, M over the composer, only while there is a selection to act on.
 *
 * The composer's resting height is the thing being protected: a permanent row of four buttons
 * costs every user a line of transcript forever to serve a gesture most messages never use.
 * Typing the markers by hand still works and always did, so the bar is an accelerator, not the
 * only door — which is exactly what makes hiding it acceptable.
 */
@Composable
internal fun FormatBar(state: TextFieldState) {
    if (state.selection.collapsed) return
    val apply: (Char) -> Unit = { marker ->
        val range = state.selection
        val wrapped = Markdown.toggleMarker(state.text.toString(), range.min, range.max, marker)
        state.edit {
            replace(0, length, wrapped.text)
            selection = TextRange(wrapped.start, wrapped.end)
        }
    }
    FormatBarRow(apply)
}

@Composable
private fun FormatBarRow(apply: (Char) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FormatButton(Icons.Filled.FormatBold, Res.string.cd_format_bold) { apply('*') }
        FormatButton(Icons.Filled.FormatItalic, Res.string.cd_format_italic) { apply('_') }
        FormatButton(Icons.Filled.FormatStrikethrough, Res.string.cd_format_strike) { apply('~') }
        FormatButton(Icons.Filled.Code, Res.string.cd_format_mono) { apply('`') }
    }
}

/**
 * One button of [FormatBar]. Icon-only, so the label is the content description and there is
 * no visible string to translate — the four glyphs are the same in every language.
 *
 * The glyph is sized and the button is not, which is this file's idiom for every other icon
 * button in it and not a stylistic preference: `IconButton` applies its own
 * `minimumInteractiveComponentSize()` and state-layer size AFTER the caller's modifier, so a
 * `size()` passed in here is silently discarded — and it is the size that guarantees the 48 dp
 * touch target a screen reader user needs to hit four buttons in a row.
 */
@Composable
private fun FormatButton(icon: ImageVector, label: StringResource, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            icon,
            contentDescription = stringResource(label),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * The media confirm step.
 *
 * One text input for the caption, wired into `sendMedia(..., caption)`, so the caption paths
 * in the preview, the notification and the edit window have a producer on this client rather
 * than being reachable only from another one. A voice note is offered no field: a caption is a
 * valid `body` on `media` and is forbidden on `voice`, and the ViewModel refuses one even if
 * this composable asked.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColumnScope.MediaSheet(media: MediaCompose, controller: ComposerMedia, voiceInPill: Boolean = false) {
    Column(Modifier.weight(1f, fill = false)) { MediaSheetContent(media, controller, voiceInPill) }
}

/** [voiceInPill]: a kept voice note is the pill's, so the sheet draws no strip for it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaSheetContent(media: MediaCompose, controller: ComposerMedia, voiceInPill: Boolean) {
    val inserting by controller.inserting.collectAsState()
    // While the full-screen preview is open it draws the line itself: it covers this sheet,
    // and in a thread this sheet is not composed at all.
    if (media.previewed() == null) MediaNoticeLine(controller, MaterialTheme.colorScheme.error)
    when (media) {
        // Keyboard items staging in the lane leave the sheet free; a quiet spinner says
        // something is on its way.
        MediaCompose.Idle -> if (inserting > 0) CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)

        is MediaCompose.Staging -> StagingRow(media)

        // The recording bar is the composer's own: it takes the pill's place.
        is MediaCompose.Recording -> Unit

        // Both numbers come from the payload, so a cap raised server-side changes this
        // sentence with no client release.
        is MediaCompose.Rejected -> Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tooLargeSentence(media.tooLarge),
                Modifier.weight(1f),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(controller::dismissMediaNotice) { Text(stringResource(Res.string.ok)) }
        }

        is MediaCompose.Draft -> if (media.staged.kind == AttachmentKind.VOICE && !voiceInPill) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        mediaKindLabel(media.staged.kind, media.staged.animated, media.staged.borderless),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        formatBytes(media.staged.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(controller::discardDraft) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(Res.string.cd_discard_attachment),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(controller::sendDraft, enabled = !media.replacing) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(Res.string.cd_send_attachment),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * "Photo is too large to send: 18.0 MB (max 10.0 MB)", in the phone's language, or, when the
 * source stated no size, "Video is over the 25.0 MB limit". The numbers come from the payload,
 * so a cap raised server-side changes the sentence with no client release; only the size units
 * are Latin letters in every language.
 */
@Composable
internal fun tooLargeSentence(tooLarge: StagingResult.TooLarge): String {
    val kind = stringResource(
        when (tooLarge.kind) {
            AttachmentKind.IMAGE -> Res.string.attach_photo
            AttachmentKind.VIDEO -> Res.string.attach_video
            AttachmentKind.VOICE -> Res.string.attach_voice_kind
            else -> Res.string.attach_document
        },
    )
    val cap = formatBytes(tooLarge.capBytes)
    return tooLarge.actualBytes?.let { stringResource(Res.string.media_too_large, kind, formatBytes(it), cap) }
        ?: stringResource(Res.string.media_over_limit, kind, cap)
}

/**
 * The composer's notice line: the app's own sentence about a keyboard item, a pick or a
 * capture, with OK to dismiss it, announced politely. The composer's media sheet draws it in
 * [color], and the full-screen preview draws it on black, so it shows wherever the user is
 * looking. The one place the reasons become sentences: resolved here, never in the controller
 * (see [MediaCompose]'s note on the generated `Res.string` accessors).
 */
@Composable
internal fun MediaNoticeLine(controller: ComposerMedia, color: Color, action: Color = Color.Unspecified) {
    val notice by controller.notice.collectAsState()
    val noticeDetail by controller.noticeDetail.collectAsState()
    val noticeCount by controller.noticeCount.collectAsState()
    val reason = notice ?: return
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when (reason) {
                // A too-large item beside an open preview carries the payload's own numbers.
                InsertNoticeReason.TooLarge -> noticeDetail?.let { tooLargeSentence(it) } ?: stringResource(Res.string.media_insert_refused)

                InsertNoticeReason.Refused -> stringResource(Res.string.media_insert_refused)

                InsertNoticeReason.FinishRecording -> stringResource(Res.string.insert_finish_recording)

                InsertNoticeReason.NotInEdit -> stringResource(Res.string.insert_not_in_edit)

                InsertNoticeReason.Busy -> stringResource(Res.string.insert_try_again)

                InsertNoticeReason.CameraOff -> stringResource(Res.string.camera_permission_off)

                InsertNoticeReason.MicOff -> stringResource(Res.string.mic_permission_off)

                InsertNoticeReason.LeftOut -> pluralStringResource(Res.plurals.pick_left_out, noticeCount, noticeCount)

                InsertNoticeReason.OverLimit -> pluralStringResource(Res.plurals.pick_over_limit, noticeCount, noticeCount)

                InsertNoticeReason.LeftOutSome -> pluralStringResource(Res.plurals.pick_left_out_some, noticeCount, noticeCount)
            },
            Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = color,
            style = MaterialTheme.typography.bodySmall,
        )
        if (reason == InsertNoticeReason.MicOff || reason == InsertNoticeReason.CameraOff) {
            TextButton(
                controller::openPermissionSettings,
                colors = ButtonDefaults.textButtonColors(contentColor = action.takeOrElse { MaterialTheme.colorScheme.primary }),
            ) {
                Text(stringResource(Res.string.settings))
            }
        }
        TextButton(
            controller::dismissMediaNotice,
            colors = ButtonDefaults.textButtonColors(contentColor = action.takeOrElse { MaterialTheme.colorScheme.primary }),
        ) {
            Text(stringResource(Res.string.ok))
        }
    }
}
