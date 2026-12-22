package chat.skein.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.data.AttachmentKind
import chat.skein.data.DraftSync
import chat.skein.data.MessageRepository
import chat.skein.db.PinnedBar
import chat.skein.format.Markdown
import chat.skein.platform.AudioPlayback
import chat.skein.resources.*
import chat.skein.resources.Res
import coil3.compose.AsyncImage
import io.ktor.http.Url
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * What a bubble can do by itself, as one object: react, delete an unsent message, open its
 * thread, vote, open a location and jump to a quote.
 */
data class BubbleActions(
    val react: (String?) -> Unit = {},
    /**
     * Replies with this message as the quote. Null on a surface with no Reply, which is the
     * thread screen: its composer already replies.
     */
    val reply: (() -> Unit)? = null,
    /** The inline Delete under a failed message; it asks first. */
    val delete: () -> Unit = {},
    /**
     * Casts, changes or retracts this device's user's vote on a poll. Null on a screen that
     * offers no voting, which renders the options as a read-only tally.
     *
     * It takes the whole [Bubble] rather than a local id because the desired end state is
     * computed from the poll's current state — single-choice replaces, multi-select toggles —
     * and that computation belongs beside the state it reads, not behind two arguments the
     * caller would have to reassemble.
     */
    val vote: ((Bubble, Long) -> Unit)? = null,
    /** Hands a location to the platform's maps app. Null on a read-only surface. */
    val openLocation: ((BubbleLocation) -> Unit)? = null,
    /** Jumps in place to a quote's parent by its server id. */
    val jumpToQuote: ((String) -> Unit)? = null,
    /** Opens who reacted, from the pill. Null where a surface has no such sheet. */
    val openReactions: (() -> Unit)? = null,
)

/**
 * A row's part in selection mode: whether it is [selected], whether anything is ([active]),
 * and the [toggle] a long-press calls — or, while [active], a tap anywhere on the row. Null
 * [toggle] is a surface with no selection.
 */
@Immutable
data class RowSelection(val selected: Boolean = false, val active: Boolean = false, val toggle: (() -> Unit)? = null)

/**
 * The types whose Edit entry is never drawn: the server refuses an edit for all of them, and
 * an entry that can only 404 teaches the user the selection bar is padded.
 */
private val NEVER_EDITABLE = setOf("voice", "contact", "location", "sticker")

/** Whether the selection bar offers Edit at all. */
internal fun editOffered(bubble: Bubble): Boolean = bubble.type !in NEVER_EDITABLE && bubble.attachment?.borderless != true

internal fun frameless(bubble: Bubble): Boolean = !bubble.deleted && (bubble.sticker != null || bubble.attachment?.borderless == true)

/**
 * The colour a bubble's text, time and tick draw in: the side's own token, `onMine` or
 * `onTheirs`, over the side's own fill.
 *
 * A FRAMELESS bubble ([frameless]) has no fill, and its meta sits in a small pill of its side's
 * fill instead, so it takes that side's META colour, which `BubbleContrastTest` gates against
 * the same fill.
 */
internal fun bubbleContentColor(bubble: Bubble, colors: SkeinBubbleColors): Color = when {
    frameless(bubble) -> if (bubble.mine) colors.mineMeta else colors.theirsMeta
    bubble.mine -> colors.onMine
    else -> colors.onTheirs
}

/**
 * Everything a bubble needs to draw and act on its BYTES, as one object.
 *
 * Grouped for [BubbleActions]' reason, one threshold later: seven of [BubbleRow]'s parameters
 * were about attached media and nothing else, and a composable with a dozen is one that gets
 * called wrongly. They belong together because they are one story — the transfer that is still
 * running, the playback head, the two resolvers that turn an id into bytes, and the three
 * things a person can do with the result — and because [MediaContent] and [StickerContent]
 * between them consume the whole set.
 */
data class BubbleMedia(
    /**
     * Upload progress as a fraction, or null when nothing is in flight. A reader, not a value:
     * only the attachment that shows it reads it, so a chunk of an upload redraws that one
     * bubble and no other.
     */
    val transfer: () -> Float? = { null },
    /**
     * The voice player's state, a reader for [transfer]'s reason: only the playing note reads
     * it.
     */
    val playback: () -> AudioPlayback? = { null },
    /** Opens the full-screen viewer. */
    val onOpen: () -> Unit = {},
    val onNeedThumbnail: () -> Unit = {},
    /**
     * The automatic animated-original fetch: starts it, hands back its cancellable [Job].
     * Defaulted to an already-completed no-op [Job], on [onNeedThumbnail]'s own rule — a
     * surface that renders no media (the thread screen's non-bubble callers) passes nothing,
     * and cancelling a completed [Job] is itself a no-op.
     */
    val onEnsureAnimated: () -> Job = { Job().apply { complete() } },
    /**
     * The local original Coil could not load — its file is gone — so the row's `local_path` is
     * cleared and the 3 MB rule fetches it again next time the bubble is on screen.
     */
    val onLocalFileMissing: () -> Unit = {},
    val decode: suspend (String, Int) -> ImageBitmap? = { _, _ -> null },
    /**
     * The sticker byte cache's resolver, defaulted like [decode] and for its reason: a surface
     * that renders no stickers passes nothing.
     */
    val stickerPath: suspend (String) -> String? = { null },
    /**
     * The sticker thumbnail's own resolver, [stickerPath]'s twin for a still frame under
     * reduce motion or before the full file has been fetched.
     */
    val stickerThumbPath: suspend (String) -> String? = { null },
    /** Hands a document to the platform's share sheet. */
    val onShare: () -> Unit = {},
    /** Fetches a quoted parent's missing thumbnail by the parent's local id. */
    val onNeedQuoteThumbnail: (String) -> Unit = {},
    val member: ((Bubble) -> BubbleMedia)? = null,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BubbleRow(
    row: TranscriptRow,
    onRetry: () -> Unit = {},
    actions: BubbleActions = BubbleActions(),
    media: BubbleMedia = BubbleMedia(),
    highlight: (() -> Float)? = null,
    maxBubbleWidth: Dp = MAX_BUBBLE_WIDTH,
    selection: RowSelection = RowSelection(),
    anchored: @Composable () -> Unit = {},
) {
    val bubble = row.bubble
    // A system row is an event in the transcript, not a message: centred, no bubble, no
    // avatar, no sender attribution, no tick. It still occupies its `seq` and still counts
    // toward unread.
    if (bubble.system) {
        SystemRow(bubble.systemText)
        return
    }
    // Hidden, not disabled, on a pending message and a tombstone ([selectable]). The
    // long-press is `combinedClickable`'s, which performs the `LongPress` haptic itself.
    val toggle = selection.toggle?.takeIf { bubble.selectable() }
    val tapState = selection.tapState(toggle)
    val joined = row.run == RunPosition.Middle || row.run == RunPosition.Last
    val wash = rememberSelectionWash(selection.selected)
    val pill = bubble.reactions.isNotEmpty() && !bubble.deleted
    val overhang = pillHeight() - PILL_OVERLAP
    val pop = rememberPillPop(bubble.reactions.takeUnless { bubble.deleted }.orEmpty().sumOf { it.count })
    // Once per bubble, not per composition: the rule scans the body for links.
    val hearts = remember(bubble) { doubleTapHearts(bubble) }
    val heart = if (!selection.active && hearts) rememberHeartToggle(bubble, actions) else null
    val swipe = rememberSwipeReply(actions.reply?.takeIf { toggle != null && !selection.active })

    CompositionLocalProvider(LocalSenderNamed provides row.senderNamed()) {
        Box(Modifier.fillMaxWidth().then(wash).then(swipe?.modifier ?: Modifier)) {
            swipe?.let { SwipeReplyIcon({ it.progress }, Modifier.align(Alignment.CenterStart).padding(start = 16.dp)) }
            Column(
                Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(swipe?.offset?.roundToInt() ?: 0, 0) }
                    .padding(start = 8.dp, end = 8.dp, top = if (joined) RUN_GAP else GROUP_GAP),
                horizontalAlignment = if (bubble.mine) Alignment.End else Alignment.Start,
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    if (row.avatarGutter) {
                        // Silent: the meta names the sender on every bubble, so the monogram
                        // is not a stop of its own. The shared Avatar keeps its semantics.
                        Box(Modifier.width(AVATAR_GUTTER).padding(bottom = if (pill) overhang else 0.dp).clearAndSetSemantics {}) {
                            if (row.showAvatar) Avatar(bubble.senderDeleted, bubble.senderName, bubble.senderAvatarUrl, size = SMALL_AVATAR)
                        }
                    }
                    Box {
                        Column(horizontalAlignment = if (bubble.mine) Alignment.End else Alignment.Start) {
                            BubbleSurface(
                                row,
                                maxBubbleWidth - if (row.avatarGutter) AVATAR_GUTTER else 0.dp,
                                actions,
                                media,
                                toggle,
                                heart,
                                highlight,
                                anchored,
                                selected = tapState,
                            )
                            if (pill) Spacer(Modifier.height(overhang))
                        }
                        if (pill) {
                            ReactionPill(
                                bubble.reactions,
                                actions.openReactions,
                                Modifier
                                    .align(if (bubble.mine) Alignment.BottomEnd else Alignment.BottomStart)
                                    .padding(horizontal = 8.dp)
                                    .then(pop),
                            )
                        }
                    }
                }
                if (pill) Spacer(Modifier.height(PILL_CLEARANCE))
                BelowBubble(row, actions, onRetry)
            }
            if (tapState != null) {
                // Touch only: TalkBack reaches the bubble, which is named, says whether it is
                // selected, and toggles on a double-tap.
                toggle?.let { tap -> Box(Modifier.matchParentSize().pointerInput(tap) { detectTapGestures(onTap = { tap() }) }) }
            }
        }
    }
}

/**
 * Whether the row is selected while a tap toggles it, or null outside selection mode or on a
 * row it skips.
 */
private fun RowSelection.tapState(toggle: (() -> Unit)?): Boolean? = if (active && toggle != null) selected else null

@Composable
internal fun rememberSelectionWash(selected: Boolean): Modifier {
    val tint = LocalBubbleColors.current.selectionTint
    val washed by animateFloatAsState(if (selected) 1f else 0f, tween(WASH_MS), label = "selectionWash")
    return if (washed > 0f) Modifier.background(tint.copy(alpha = tint.alpha * washed)) else Modifier
}

@Composable
private fun BelowBubble(row: TranscriptRow, actions: BubbleActions, onRetry: () -> Unit) {
    val bubble = row.bubble
    var askDelete by remember(bubble.localId) { mutableStateOf(false) }
    Column(
        Modifier.padding(start = if (row.avatarGutter) AVATAR_GUTTER else 0.dp),
        horizontalAlignment = if (bubble.mine) Alignment.End else Alignment.Start,
    ) {
        /*
         * A failed message stays visible across restarts and is never silently discarded; tap
         * to retry reuses the original client_id. Inline, because a failed message has no
         * `seq` and cannot be selected. Its Delete asks first.
         */
        if (bubble.sendState == SendState.Failed) {
            Row {
                TextButton(onRetry) { Text(stringResource(Res.string.retry)) }
                TextButton({ askDelete = true }) { Text(stringResource(Res.string.delete)) }
            }
        }
    }
    if (askDelete) {
        DeleteConfirmDialog(
            count = 1,
            unsent = true,
            onConfirm = {
                askDelete = false
                actions.delete()
            },
            onDismiss = { askDelete = false },
        )
    }
}

/**
 * The bubble itself: its fill in the run's shape, or no frame at all for a frameless message (a
 * sticker, a keyboard sticker, a jumbo emoji), and the content inside.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleSurface(
    row: TranscriptRow,
    maxWidth: Dp,
    actions: BubbleActions,
    media: BubbleMedia,
    longPress: (() -> Unit)?,
    doubleTap: (() -> Boolean)?,
    highlight: (() -> Float)?,
    anchored: @Composable () -> Unit,
    selected: Boolean? = null,
) {
    val bubble = row.bubble
    val colors = LocalBubbleColors.current
    // The heart a double tap adds pops over the bubble for 300ms, unless motion is reduced.
    val pop = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()
    val replyLabel = stringResource(Res.string.action_reply)
    val reply = actions.reply?.takeIf { longPress != null }
    val uri = LocalUriHandler.current
    val links = if (bubble.deleted) emptyList() else linkActions(bubble.body)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val corners = bubbleShape(row.run, bubble.mine, rtl)
    val shape = corners.shape()
    val noFrame = frameless(bubble) || row.jumbo != null
    val visual = visualMedia(bubble)
    Box(
        Modifier
            .widthIn(max = maxWidth)
            .then(if (visual) Modifier.width(MEDIA_WIDTH + MEDIA_INSET * 2) else Modifier)
            .testTag(BubbleTags.BUBBLE)
            .then(
                if (noFrame) {
                    Modifier
                } else {
                    Modifier
                        .background(if (bubble.mine) colors.mineFill else colors.theirsFill, shape)
                        .then(if (bubble.mine) Modifier else Modifier.border(1.dp, colors.theirsBorder, shape))
                },
            )
            .combinedClickable(
                interactionSource = null,
                indication = null,
                enabled = longPress != null || doubleTap != null,
                // In selection mode a click toggles, which is what TalkBack's double-tap
                // sends.
                onClick = { if (selected != null) longPress?.invoke() },
                onLongClick = longPress,
                onDoubleClick = doubleTap?.let { toggleHeart ->
                    {
                        if (toggleHeart() && !reduceMotion) {
                            scope.launch {
                                pop.snapTo(1f)
                                pop.animateTo(0f, tween(HEART_POP_MS))
                            }
                        }
                    }
                },
            )
            .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier)
            .then(
                if (reply != null || links.isNotEmpty()) {
                    Modifier.semantics {
                        customActions = listOfNotNull(
                            reply?.let {
                                CustomAccessibilityAction(replyLabel) {
                                    it()
                                    true
                                }
                            },
                        ) + links.map { (label, target) ->
                            CustomAccessibilityAction(label) {
                                runCatching { uri.openUri(target) }
                                true
                            }
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        CompositionLocalProvider(LocalContentColor provides bubbleContentColor(bubble, colors)) {
            BubbleContent(row, corners, actions, media, longPress)
        }
        // The jump flash: `highlightTint` in the bubble's own shape, fading over 1.2 s. Its
        // strength is read while drawing, so the fade redraws this layer and recomposes
        // nothing.
        if (highlight != null) {
            val tint = colors.highlightTint
            Box(
                Modifier.matchParentSize().drawBehind {
                    val strength = highlight()
                    if (strength >
                        0f
                    ) {
                        drawOutline(shape.createOutline(size, layoutDirection, this), tint.copy(alpha = tint.alpha * strength))
                    }
                },
            )
        }
        if (pop.value > 0f) {
            Text(
                HEART,
                fontSize = 40.sp,
                modifier = Modifier.align(Alignment.Center).graphicsLayer {
                    val grow = 1.4f - 0.6f * pop.value
                    scaleX = grow
                    scaleY = grow
                    alpha = pop.value
                },
            )
        }
        anchored()
    }
}

/**
 * Whether a double tap hearts this bubble: acknowledged plain text with no media, no card, no
 * poll and no link. Narrow on purpose: a double tap makes every single tap on its target wait
 * out the double-tap timeout, and that wait must never reach a photo's open or a link's tap.
 */
internal fun doubleTapHearts(bubble: Bubble): Boolean = bubble.menuable() &&
    !bubble.system &&
    bubble.type == "text" &&
    bubble.attachment == null &&
    bubble.poll == null &&
    bubble.preview?.renderable != true &&
    linkRuns(Markdown.plain(bubble.body.orEmpty())).isEmpty()

internal const val HEART = "\u2764\uFE0F"
private const val HEART_POP_MS = 300
private const val WASH_MS = 120

/**
 * A double tap's heart, toggled against mine, with a `Confirm` haptic; true when it added one.
 */
@Composable
private fun rememberHeartToggle(bubble: Bubble, actions: BubbleActions): () -> Boolean {
    val haptics = LocalHapticFeedback.current
    val hearted = bubble.reactions.any { it.mine && it.emoji == HEART }
    return {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        actions.react(if (hearted) null else HEART)
        !hearted
    }
}

/** A photo or video drawn in a frame: the bubble takes the picture's width, 3dp inset. */
private fun visualMedia(bubble: Bubble): Boolean = !bubble.deleted &&
    !frameless(bubble) &&
    (bubble.attachment?.kind == AttachmentKind.IMAGE || bubble.attachment?.kind == AttachmentKind.VIDEO)

/**
 * What is inside the bubble: the sender's name, the quotation, the content for this row's kind,
 * and the meta wherever its kind puts it: on the last line of text, on its own line after other
 * content, on the picture, or in a pill under a frameless message.
 *
 * A tombstone renders as a deletion and nothing else. The server nulls the body and unbinds the
 * attachment, so there is nothing left to show — and showing the copy this device still holds
 * would contradict the tombstone in the one place a deleted photograph must not survive.
 */
@Composable
private fun BubbleContent(
    row: TranscriptRow,
    corners: BubbleCorners,
    actions: BubbleActions,
    media: BubbleMedia,
    longPress: (() -> Unit)?,
) {
    val bubble = row.bubble
    val jumbo = row.jumbo
    when {
        bubble.deleted -> TextBubble(row, deleted = true)

        jumbo != null -> Column(horizontalAlignment = Alignment.End) {
            FramelessHead(row, actions, media, Modifier.align(headAlignment(bubble)))
            Text(bubble.body.orEmpty().trim(), fontSize = jumboFontSize(jumbo), lineHeight = jumboFontSize(jumbo) * JUMBO_LINE)
            FramelessMetaPill(bubble, Modifier.padding(top = 2.dp))
        }

        bubble.sticker != null -> Column(horizontalAlignment = Alignment.End) {
            FramelessHead(row, actions, media, Modifier.align(headAlignment(bubble)))
            StickerContent(requireNotNull(bubble.sticker), media.stickerPath, media.stickerThumbPath, media.decode)
            FramelessMetaPill(bubble, Modifier.padding(top = 2.dp))
        }

        frameless(bubble) -> Column(horizontalAlignment = Alignment.End) {
            FramelessHead(row, actions, media, Modifier.align(headAlignment(bubble)))
            MediaContent(requireNotNull(bubble.attachment), media, longPress)
            FramelessMetaPill(bubble, Modifier.padding(top = 2.dp))
        }

        row.album != null -> AlbumContent(row, media, longPress)

        visualMedia(bubble) -> Column(Modifier.width(IntrinsicSize.Max).padding(MEDIA_INSET)) {
            SenderName(row, Modifier.padding(start = 5.dp, top = 2.dp, bottom = 4.dp))
            bubble.quote?.let { BubbleQuoteBlock(bubble, it, actions, media, Modifier.padding(bottom = 3.dp)) }
            val caption = bubble.body
            // The time pill sits over the picture but beside its tap target, not inside it:
            // inside, its sentence merged into the picture's own node and left the bubble,
            // where TalkBack's Reply lives, with no name at all.
            Box {
                MediaContent(requireNotNull(bubble.attachment), media, longPress, shape = corners.inner(MEDIA_INSET))
                if (caption.isNullOrEmpty()) ScrimMetaPill(bubble, Modifier.align(Alignment.BottomEnd))
            }
            if (!caption.isNullOrEmpty()) {
                // As wide as the picture, so the time sits at the bubble's bottom-end, not
                // after a short caption under the picture's left side.
                TrailingMetaLayout(
                    text = { onLayout -> BodyText(caption, bubble.mine, longPress, onLayout) },
                    meta = { BubbleMeta(bubble) },
                    modifier = Modifier.fillMaxWidth().padding(start = 5.dp, end = 5.dp, top = 5.dp, bottom = 3.dp),
                )
            }
        }

        else -> RichBubble(row, actions, media, longPress)
    }
}

/**
 * Text, or text with other content (a document, a voice note, a preview card, a poll, a card):
 * text-last bubbles put the meta on the last line, anything else puts it on its own line at
 * the end.
 */
@Composable
private fun RichBubble(row: TranscriptRow, actions: BubbleActions, media: BubbleMedia, longPress: (() -> Unit)?) {
    val bubble = row.bubble
    val richLast = bubble.attachment != null ||
        bubble.preview?.renderable == true ||
        bubble.poll != null ||
        bubble.contact != null ||
        bubble.location != null
    if (!richLast) {
        TextBubble(row, deleted = false, actions = actions, media = media, longPress = longPress)
        return
    }
    Column(Modifier.width(IntrinsicSize.Max).padding(horizontal = TEXT_PADDING_H, vertical = TEXT_PADDING_V)) {
        SenderName(row)
        bubble.quote?.let { BubbleQuoteBlock(bubble, it, actions, media) }
        bubble.attachment?.let { MediaContent(it, media, longPress) }
        // A media message with no caption renders no text row at all.
        val body = bubble.body
        if (!body.isNullOrEmpty()) BodyText(body, bubble.mine, longPress)
        bubble.preview?.let { LinkPreviewCard(it) }
        bubble.poll?.let { poll ->
            PollContent(poll, actions.vote?.let { vote -> { index -> vote(bubble, index) } }, bubble.mine, bubble.senderName)
        }
        bubble.contact?.let { ContactCard(it, bubble.mine) }
        bubble.location?.let { LocationCard(it, bubble.mine, actions.openLocation, longPress) }
        BubbleMeta(bubble, Modifier.align(Alignment.End).padding(top = 2.dp))
    }
}

@Composable
private fun FramelessHead(row: TranscriptRow, actions: BubbleActions, media: BubbleMedia, modifier: Modifier = Modifier) {
    val bubble = row.bubble
    val quote = bubble.quote
    if (!row.senderNamed() && quote == null) return
    val colors = LocalBubbleColors.current
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier
            .padding(bottom = 4.dp)
            .widthIn(max = MEDIA_WIDTH)
            .width(IntrinsicSize.Max)
            .clip(shape)
            .background(if (bubble.mine) colors.mineFill else colors.theirsFill)
            .then(if (bubble.mine) Modifier else Modifier.border(1.dp, colors.theirsBorder, shape))
            .padding(horizontal = 8.dp, vertical = 5.dp),
    ) {
        SenderName(row)
        quote?.let { BubbleQuoteBlock(bubble, it, actions, media) }
    }
}

/**
 * Whether [SenderName] draws a name over this row: it starts a run and there is a name to
 * draw.
 */
private fun TranscriptRow.senderNamed(): Boolean = showName && (bubble.senderDeleted || bubble.senderName != null)

/**
 * The head sits on the message's own side: under the avatar's edge for theirs, at the end for
 * mine.
 */
private fun headAlignment(bubble: Bubble): Alignment.Horizontal = if (bubble.mine) Alignment.End else Alignment.Start

/** The quote inside a bubble: the block, with a tap that jumps to the original. */
@Composable
private fun BubbleQuoteBlock(
    bubble: Bubble,
    quote: BubbleQuote,
    actions: BubbleActions,
    media: BubbleMedia,
    modifier: Modifier = Modifier,
) {
    val jump = actions.jumpToQuote
    QuoteBlock(
        quote = quote,
        onClick = jump?.let { { it(quote.messageId) } },
        inBubble = true,
        modifier = modifier.fillMaxWidth().padding(bottom = 4.dp),
        onMineFill = bubble.mine,
        decode = media.decode,
        onNeedThumbnail = media.onNeedQuoteThumbnail,
    )
}

/** A text bubble, or a tombstone: the body with the meta on its last line when it fits. */
@Composable
private fun TextBubble(
    row: TranscriptRow,
    deleted: Boolean,
    actions: BubbleActions = BubbleActions(),
    media: BubbleMedia = BubbleMedia(),
    longPress: (() -> Unit)? = null,
) {
    val bubble = row.bubble
    // As wide as the body, the name or the quote, whichever is widest; the quote spans it and
    // the time sits at its end.
    BubbleTextColumn(
        name = { SenderName(row) },
        quote = { if (!deleted) bubble.quote?.let { BubbleQuoteBlock(bubble, it, actions, media) } },
        body = {
            TrailingMetaLayout(
                text = { onLayout ->
                    if (deleted) {
                        Text(
                            stringResource(Res.string.message_deleted),
                            style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                            color = LocalContentColor.current.copy(alpha = 0.7f),
                            onTextLayout = onLayout,
                        )
                    } else {
                        BodyText(bubble.body.orEmpty(), bubble.mine, longPress, onLayout)
                    }
                },
                meta = { BubbleMeta(bubble) },
            )
        },
        modifier = Modifier.padding(horizontal = TEXT_PADDING_H, vertical = TEXT_PADDING_V),
    )
}

/**
 * The sender's name, on the first bubble of a run from someone else in a group: 13sp SemiBold
 * in [bubbleNameColor], stepped to 4.5:1 on the received fill while the avatar keeps the spool
 * itself. A deleted account reads the localised tombstone name.
 */
@Composable
internal fun SenderName(row: TranscriptRow, modifier: Modifier = Modifier) {
    if (!row.showName) return
    val bubble = row.bubble
    val name = if (bubble.senderDeleted) stringResource(Res.string.deleted_account) else bubble.senderName ?: return
    Text(
        name,
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
        color = bubbleNameColor(SkeinPalette.spoolFor(name), LocalBubbleColors.current.theirsFill),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(bottom = 2.dp),
    )
}

private val RUN_GAP = 2.dp
private val GROUP_GAP = 8.dp
internal val AVATAR_GUTTER = 36.dp
private val SMALL_AVATAR = 28.dp
private val TEXT_PADDING_H = 10.dp
private val TEXT_PADDING_V = 6.dp
internal val MEDIA_INSET = 3.dp

/**
 * The reaction pill overlaps the bubble by this much; 2dp more keep the next row clear of it.
 */
private val PILL_OVERLAP = 10.dp
private val PILL_CLEARANCE = 2.dp
private const val JUMBO_LINE = 1.15f

internal val MAX_BUBBLE_WIDTH = 520.dp

/**
 * The sticker bubble's content: borderless, occupying its wire-carried aspect at up to
 * [STICKER_BUBBLE_DP] on the long edge before any byte arrives.
 */
@Composable
private fun StickerContent(
    sticker: BubbleSticker,
    resolve: suspend (String) -> String?,
    resolveThumb: suspend (String) -> String?,
    decode: suspend (String, Int) -> ImageBitmap?,
) {
    val reduceMotion = rememberReduceMotion()
    var requested by remember(sticker.stickerId) { mutableStateOf(false) }
    val playing = stickerShouldPlay(sticker.animated, reduceMotion, requested)

    var path by remember(sticker.stickerId, playing) { mutableStateOf<String?>(null) }
    var stillImage by remember(sticker.stickerId, playing) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(sticker.stickerId, playing) {
        if (playing) {
            path = resolve(sticker.stickerId)
        } else {
            stillImage = resolveThumb(sticker.stickerId)?.let { decode(it, STICKER_EDGE_PX) }
        }
    }

    val width = if (sticker.width > 0) sticker.width else 512L
    val height = if (sticker.height > 0) sticker.height else 512L
    val ratio = width.toFloat() / height.toFloat()
    // "Sticker: <emoji>" where there is one — a catalogued sticker this device has never
    // opened the picker on (a received one) still carries its own emoji on the sidecar.
    val label = sticker.emoji?.let { "Sticker: $it" }
    var box = Modifier
        .widthIn(max = STICKER_BUBBLE_DP.dp)
        .aspectRatio(if (ratio.isFinite() && ratio > 0f) ratio else 1f)
    if (label != null) box = box.semantics { contentDescription = label }
    if (sticker.animated && !playing) box = box.clickable(onClickLabel = label) { requested = true }

    Box(box) {
        if (playing && path != null) {
            AsyncImage(model = requireNotNull(path).toPath(), contentDescription = null, modifier = Modifier.fillMaxSize())
        } else {
            stillImage?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
            // A play mark only under reduce motion — the ordinary path is already fetching the
            // still thumbnail and will play automatically the instant motion allows it.
            if (sticker.animated && reduceMotion) {
                Text("▶", style = MaterialTheme.typography.titleMedium, modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

private const val STICKER_BUBBLE_DP = 160

/**
 * Whether a sticker bubble plays, as a pure function for the same reason
 * [animatedBubbleVisual] is: a still sticker never plays regardless of motion or a tap, an
 * animated one plays whenever motion is allowed, and under reduce motion only once tapped.
 */
internal fun stickerShouldPlay(animated: Boolean, reduceMotion: Boolean, requested: Boolean): Boolean =
    animated && (!reduceMotion || requested)

/**
 * The link-preview card: the image if there is one, then the title, then the description,
 * beneath the body of the bubble that carries the link.
 */
@Composable
private fun LinkPreviewCard(preview: BubbleLinkPreview) {
    // A card carrying only the URL would be a second copy of the text directly above it.
    if (!preview.renderable) return
    val uriHandler = LocalUriHandler.current
    Column(
        Modifier
            .padding(top = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable { runCatching { uriHandler.openUri(preview.url) } },
    ) {
        // The card's own ground, so its own ink: inside a sent bubble the inherited content
        // colour is the white meant for the indigo fill.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            LinkPreviewContent(preview)
        }
    }
}

/** The card's image, then its host, title and description. */
@Composable
private fun LinkPreviewContent(preview: BubbleLinkPreview) {
    preview.imageUrl?.let { url ->
        AsyncImage(
            model = url,
            contentDescription = null,
            modifier = Modifier.fillMaxWidth().height(LINK_PREVIEW_IMAGE_HEIGHT),
            // The server squares nothing here — the image is re-encoded and bounded at 512
            // with its own aspect — so the band is cropped rather than stretched.
            contentScale = ContentScale.Crop,
        )
    }
    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        // Where it leads, before what it says about itself: a stranger's page chose the title.
        runCatching { Url(preview.url).host }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        preview.title?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        preview.description?.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The image band's height. Fixed rather than derived from an aspect ratio, unlike a media
 * bubble's: `link_preview` carries no dimensions — the wire object is four strings — so there
 * is nothing to reserve a box from, and a card whose height moved when the bytes landed would
 * reflow the transcript under the user's thumb.
 */
private val LINK_PREVIEW_IMAGE_HEIGHT = 128.dp

@Composable
internal fun PinBar(bar: PinnedBar, onJump: (() -> Unit)?, onUnpin: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
            .then(if (onJump != null) Modifier.clickable(onClick = onJump) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("📌", style = MaterialTheme.typography.labelMedium)
        Text(
            // Styled rather than stripped: the bar is one line of the message itself, so it
            // reads as the message reads. The attachment word is a string of ours and never a
            // body, so it is never handed to the parser.
            bar.body?.let { formatted(it) } ?: AnnotatedString(stringResource(Res.string.pin_bar_attachment)),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        onUnpin?.let { unpin ->
            IconButton(onClick = unpin, modifier = Modifier.size(24.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(Res.string.action_unpin),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * A body as it is drawn: `bold`, `_italic_`, `~strike~`, `` `mono` `` and the `@handle` runs,
 * in one pass.
 *
 * This replaced `mentionStyled`, which applied the mention pass alone. All of the arithmetic —
 * and the reason the mention ranges are taken over the parser's output rather than over the raw
 * body — lives in [styledBody], which is pure and unit-tested; this is only where the theme's
 * one input comes from. [MONO_GROUND_ALPHA] explains why that input is the content colour
 * rather than a fixed tint.
 */
@Composable
private fun formatted(body: String): AnnotatedString = styledBody(body, LocalContentColor.current.copy(alpha = MONO_GROUND_ALPHA))

/**
 * A contact card: monogram, name, handle. The card is a live reference — the ViewModel
 * substitutes the local `user` row's name when this device holds one — and deliberately not a
 * DM-opening shortcut: starting a conversation stays the deliberate act it already is, so the
 * card informs and does not navigate.
 */
@Composable
private fun ContactCard(contact: BubbleContact, mine: Boolean) {
    val card = cardColors(LocalContentColor.current, LocalBubbleColors.current, mine)
    // The tombstone wins over both the live substitution and the wire fallback: a deleted
    // account's card names nobody, exactly as every other surface a user is drawn on does.
    val shown = if (contact.deleted) {
        stringResource(Res.string.deleted_account)
    } else {
        contact.displayName?.takeIf { it.isNotBlank() }
            ?: contact.username?.takeIf { it.isNotBlank() }
            ?: stringResource(Res.string.contact_card_unknown)
    }
    Row(
        Modifier
            .padding(top = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(card.fill)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(SkeinPalette.spoolFor(shown)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                // The bare "?" and no initials, the same monogram [avatarRender] draws for a
                // deleted account everywhere else.
                if (contact.deleted) "?" else shown.take(1).uppercase(),
                color = androidx.compose.ui.graphics.Color.White,
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Column {
            Text(shown, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            // No handle for a deleted account — its username is nulled server-side regardless,
            // but a card synced before deletion may still hold a stale copy.
            if (!contact.deleted) {
                contact.username?.let {
                    Text("@$it", style = MaterialTheme.typography.labelSmall, color = card.secondary)
                }
            }
        }
    }
}

/**
 * A static location: a card that HANDS off to the platform's maps app — no embedded map, no
 * tile request, per the recorded vendor decision. The coordinate is printed because it is the
 * content: a recipient with no maps app installed still received a usable fact.
 *
 * The card's tap opens the map, so it takes the press and has to hand the long-press on to
 * [longPress] itself, as a photo does: a plain `clickable` swallowed it, and a long-press on
 * the card selected nothing where the contact card beside it selected its message.
 */
@Composable
private fun LocationCard(location: BubbleLocation, mine: Boolean, onOpen: ((BubbleLocation) -> Unit)?, longPress: (() -> Unit)?) {
    val card = cardColors(LocalContentColor.current, LocalBubbleColors.current, mine)
    Row(
        Modifier
            .padding(top = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(card.fill)
            .then(if (onOpen != null) Modifier.combinedClickable(onLongClick = longPress) { onOpen(location) } else Modifier)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("📍", style = MaterialTheme.typography.titleMedium)
        Column {
            location.label?.takeIf { it.isNotBlank() }?.let {
                Text(isolateLinks(it), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            }
            Text(
                formatCoordinate(location.lat, location.lng),
                style = MaterialTheme.typography.labelSmall,
                color = card.secondary,
            )
        }
    }
}

/**
 * A contact or location card's fill and its secondary line's colour (the handle, the
 * coordinates).
 */
internal data class CardColors(val fill: Color, val secondary: Color)

internal fun cardColors(content: Color, colors: SkeinBubbleColors, mine: Boolean): CardColors {
    val fill = content.copy(alpha = colors.quoteTintAlpha)
    val onCard = fill.compositeOver(if (mine) colors.mineFill else colors.theirsFill)
    return CardColors(fill = fill, secondary = bubbleNameColor(if (mine) colors.mineMeta else colors.theirsMeta, onCard))
}

/** A poll's options beneath its question. */
@Composable
private fun PollContent(poll: BubblePoll, onVote: ((Long) -> Unit)?, mine: Boolean, author: String?) {
    val total = poll.totalVotes
    val colors = LocalBubbleColors.current
    val accent = bubbleNameColor(SkeinPalette.spoolFor(author), colors.theirsFill)
    val (track, fill) = pollBarColors(mine, accent, colors)
    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        poll.options.forEach { option ->
            // Guard the division rather than the caller: a poll nobody has voted in is the
            // ordinary first state, not an edge case.
            val fraction = if (total == 0L) 0f else option.count.toFloat() / total.toFloat()
            val percent = (fraction * 100).roundToInt()
            val votable = onVote != null && !poll.closed
            val role = if (poll.multi) Role.Checkbox else Role.RadioButton
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .then(
                        if (votable) {
                            Modifier.selectable(selected = option.mine, role = role) { onVote(option.index) }
                        } else {
                            Modifier.semantics { this.role = role }
                        },
                    )
                    .semantics(mergeDescendants = true) {}
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (poll.multi) {
                    Checkbox(checked = option.mine, onCheckedChange = null, modifier = Modifier.size(POLL_CONTROL))
                } else {
                    RadioButton(selected = option.mine, onClick = null, modifier = Modifier.size(POLL_CONTROL))
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            isolateLinks(option.label),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (option.mine) FontWeight.SemiBold else null,
                            modifier = Modifier.weight(1f),
                        )
                        Text("$percent%", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${option.count}",
                            style = MaterialTheme.typography.labelSmall,
                            color = LocalContentColor.current.copy(alpha = 0.7f),
                        )
                    }
                    LinearProgressIndicator(
                        progress = { fraction },
                        color = fill,
                        trackColor = track,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).height(4.dp),
                    )
                }
            }
        }
        Text(
            pollFooterText(total, poll.multi, poll.closed),
            style = MaterialTheme.typography.labelSmall,
            color = LocalContentColor.current.copy(alpha = 0.7f),
        )
    }
}

private val POLL_CONTROL = 20.dp
