package chat.skein.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import chat.skein.data.DraftSync
import chat.skein.data.MessageRepository
import chat.skein.data.TransferProgress
import chat.skein.db.ChatList
import chat.skein.db.ScheduledStrip
import chat.skein.format.Markdown
import chat.skein.net.REPORT_NOTE_MAX
import chat.skein.net.REPORT_REASONS
import chat.skein.platform.AudioPlayback
import chat.skein.resources.*
import chat.skein.resources.Res
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Whether a composer change is the user editing the text, which is the only thing that makes a
 * field authoritative over a stored draft and the only thing that is composition in progress.
 *
 * A `TextFieldValue` changes for three reasons and they are not the same event: the user types,
 * the user moves the caret or drags a selection, and this screen seeds the field from
 * `conversation.draft`. Only the first is typing.
 */
internal fun composerEditedBy(before: String, after: String, edited: Boolean): Boolean = edited || before != after

/**
 * What the composer field must hold once `conversation.draft` has moved underneath it, or null
 * for leave the field exactly as it is.
 */
internal fun composerSeedFor(stored: String?, field: String, focused: Boolean): String? {
    val text = stored.orEmpty()
    if (field == text) return null
    if (field.isEmpty()) return text.ifEmpty { null }
    return if (focused) null else text
}

/**
 * The typing signal, as a pure decision.
 *
 * Unsent text is not composition in progress. A stored draft makes the composer non-blank on
 * the first composition with no keystroke behind it, so a signal keyed on the text alone posts
 * `typing = true` to the peer for as long as the screen is open — "Asha is typing…" about a
 * composer nobody is composing in, refreshed every [TYPING_REFRESH_MS] and charged against the
 * `t:` limiter's budget. [edited] is what tells the two apart, and [composerEditedBy] is what
 * keeps [edited] honest.
 */
internal fun typingSignal(text: String, edited: Boolean): Boolean = edited && text.isNotBlank()

/**
 * [MentionRow]'s completion: what the whole field must read once a chip is tapped, extracted as
 * its own pure step so it can be held by a test rather than only by [MentionRow]'s reading of
 * it.
 */
internal fun mentionCompletion(text: String, username: String): String = text.substringBeforeLast('@') + "@$username "

/**
 * What a conversation screen draws differently while the message-request gate stands — the
 * whole of it, as one value.
 *
 * @property banner the request banner, with Accept and Block, over the transcript. Gone once the
 *  reader has blocked, because an Accept beside a `BlockedComposer` is two controls describing
 *  contradictory states of one relationship — and the server would honour the Accept.
 * @property pendingNote the one line telling the requester their request has not been answered.
 * @property attachments whether the paperclip and the media affordances are offered at all.
 * @property calls whether the two call buttons are drawn in the header.
 */
internal data class RequestAffordances(val banner: Boolean, val pendingNote: Boolean, val attachments: Boolean, val calls: Boolean)

/** The message-request gate's effect on this screen, decided once. */
internal fun requestAffordances(
    request: Boolean,
    pending: Boolean,
    isGroup: Boolean,
    hasPeer: Boolean,
    blocked: Boolean = false,
): RequestAffordances = RequestAffordances(
    banner = request && !blocked,
    // Mutually exclusive at the source (`ConversationSerialiser` tests `request` first and
    // emits at most one key), and made mutually exclusive HERE too, so a payload that somehow
    // carried both cannot draw a banner asking the reader to accept and a line telling them to
    // wait, one above the other.
    pendingNote = pending && !request,
    attachments = !request,
    calls = !isGroup && hasPeer && !request && !pending,
)

@OptIn(ExperimentalComposeUiApi::class) // the common BackHandler, as AuthScreen's
@Composable
fun ConversationScreen(
    vm: ConversationViewModel,
    onBack: () -> Unit,
    onOpenMembers: () -> Unit = {},
    onViewImage: (String) -> Unit = {},
    onOpenThread: (String) -> Unit = {},
    onOpenGallery: () -> Unit = {},
    /**
     * Opens Settings › Help › Acknowledgements, from the sticker picker's credit line — the
     * web's own `onOpenHelp` threading, one client over.
     */
    onOpenAcknowledgements: (() -> Unit)? = null,
) {
    val state by vm.state.collectAsState()
    val listState = rememberLazyListState()
    var composerEdited by remember { mutableStateOf(false) }
    var seeding by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var previous = vm.composer.text.toString()
        snapshotFlow { vm.composer.text.toString() }
            .collect { text ->
                composerEdited = if (seeding) {
                    seeding = false
                    composerEdited
                } else {
                    composerEditedBy(previous, text, composerEdited)
                }
                previous = text
            }
    }
    /*
     * The composer's focus, held here as well as reported to the repository, because
     * [DraftEffects] needs the same fact about the field that `DraftSync.decide` needs about
     * the row. One flag, one edge, two consumers — a second source for it is a second chance to
     * disagree with the rule the row obeys.
     */
    var composerFocused by remember { mutableStateOf(false) }
    val onComposerFocus: (Boolean) -> Unit = {
        composerFocused = it
        vm.composerFocus(it)
    }
    // The resolved background: override, else this device's default, else null, which is the
    // appearance the application has today. Device-local by construction — collecting it
    // issues nothing and choosing one sends nothing.
    val wallpaper by vm.wallpaper.collectAsState()

    // Where the list opens (the first unread under its divider, or a jump's target), keeping
    // its place across the viewer, the ⌄ button and the floating date are the Transcript's. A
    // route jump arrives as `jumpSeq`; a drained one lands later.
    val jumpSeq by vm.jumpSeq.collectAsState()
    val jump by vm.jump.collectAsState()
    val mayReply by vm.mayReply.collectAsState()

    // Reading marks read only while the reader is present. Keyed on the newest row and on app
    // foreground: a new message with the app foregrounded marks read now; one arriving while
    // backgrounded waits for the flip back to true. "Present", not merely foregrounded: under
    // the lock overlay nobody is reading.
    val appPresent by vm.appPresent.collectAsState()
    LaunchedEffect(state.newestLocalId, appPresent) {
        if (appPresent) vm.onRead()
    }

    DraftEffects(vm, state.draft, composerEdited, composerFocused) { seed ->
        seeding = true
        vm.composer.edit {
            replace(0, length, seed)
            selection = TextRange(seed.length)
        }
    }

    /*
     * One POST on the empty↔non-empty edge, then re-posted on an interval while the composer
     * stays non-empty.
     *
     * The comment beside this effect always promised "refreshed every few seconds while
     * typing", and the effect never did it: keyed on a Boolean, it fires exactly once per edge,
     * so a receiver's local timeout — which `TypingChanged` and the `t:` limiter both describe
     * as existing behaviour — had nothing to be refreshed against. The loop is the missing
     * half; see [TYPING_REFRESH_MS] for the interval and for the `t:` arithmetic that sets its
     * floor.
     */
    val composerText = vm.composer.text.toString()
    LaunchedEffect(typingSignal(composerText, composerEdited)) {
        val typing = typingSignal(composerText, composerEdited)
        vm.onTyping(typing)
        if (!typing) return@LaunchedEffect
        while (true) {
            delay(TYPING_REFRESH_MS)
            vm.onTyping(true)
        }
    }

    /*
     * The presence poll, DM only and only while this screen is resumed — `LaunchedEffect` is
     * cancelled when the composition leaves, which is exactly the "stop when not resumed"
     * rule, and re-entering relaunches it with an immediate read because the answer may have
     * changed while away.
     *
     * Keyed on the peer id so opening a different conversation restarts it and nothing else
     * does.
     */
    val peerId = state.peerUserId
    LaunchedEffect(peerId) { peerId?.let { vm.pollPresence(it) } }

    // One batched `GET /users?ids=` per newly-unresolved set: a sender or an event participant
    // this device holds no profile for — a departed member, typically, whom no roster can
    // cover — is fetched rather than rendered as "Someone". Keyed on the set, so it fires when
    // the set changes and not once per recomposition.
    LaunchedEffect(state.unresolvedUserIds) { vm.resolveProfiles(state.unresolvedUserIds) }

    /*
     * The one background insertion point in the product.
     *
     * This `Scaffold` was the only list screen not passing a `containerColor` — `:272`,
     * `:1001`, `:1219` and `:2883` all do, and `:3546` passes `Color.Black` for the viewer — so
     * making it explicit is consistent with its siblings rather than novel. With no wallpaper
     * chosen it passes `colorScheme.background`, which is exactly what the bare `Scaffold`
     * defaulted to: an installation that updates and chooses nothing is byte-identical on
     * screen.
     */
    val stops = wallpaper?.stopsFor(isSystemInDarkTheme())
    val canPin by vm.canPin.collectAsState()
    val selection by vm.selection.collectAsState()
    BackHandler(enabled = selection.isNotEmpty()) { vm.clearSelection() }
    // One host for every one-line notice this screen posts: "Copied" first.
    val snackbar = remember { SnackbarHostState() }
    // Held here, not in the bar: the bar leaves the screen the moment Copy ends selection, and
    // its notice must outlive it.
    val notice = rememberNotice(snackbar)
    val copy = rememberCopy(notice)
    var listTop by remember { mutableIntStateOf(0) }
    var pickerFor by remember { mutableStateOf<String?>(null) }
    val barHost = ReactionBarHost(topPx = listTop, onMore = { pickerFor = it }).takeIf { pickerFor == null }
    var noticeHeight by remember { mutableIntStateOf(0) }
    CompositionLocalProvider(LocalNotice provides notice) {
        WithPreview(vm, state) {
            Scaffold(containerColor = stops?.first() ?: MaterialTheme.colorScheme.background) { padding ->
                val ground = stops?.let { Modifier.background(wallpaperBrush(it)) } ?: Modifier
                Column(Modifier.fillMaxSize().padding(padding).then(ground)) {
                    HeaderOrBar(selection, { ConversationTopBar(vm, state, onBack, onOpenMembers, onOpenGallery) }) { chosen ->
                        ConversationSelectionBar(vm, state, chosen, canPin, copy, onOpenThread)
                    }

                    CatchingUpNote(vm.awaitsJump && jumpSeq == null)

                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize().clipToBounds()) {
                            val affordances =
                                requestAffordances(state.request, state.pending, state.isGroup, state.peerUserId != null, state.blocked)
                            if (affordances.banner) {
                                Column(Modifier.verticalScroll(rememberScrollState())) { RequestBanner(vm, state) }
                            }
                            if (affordances.pendingNote) PendingNotice()

                    /*
                     * The pin bar: the newest pinned, live message, DERIVED from the pin
                     * table's one-row query and stored nowhere.
                     */
                            val pinBar by vm.pinBar.collectAsState()
                            pinBar?.let { bar ->
                                PinBar(
                                    bar = bar,
                                    onJump = bar.seq?.let { seq -> { vm.jumpToSeq(seq) } },
                                    onUnpin = if (canPin) {
                                        { vm.pin(bar.message_local_id, false) }
                                    } else {
                                        null
                                    },
                                )
                            }

                            Transcript(
                                rows = state.rows,
                                listState = listState,
                                ready = state.markerRead,
                                jumpTarget = vm.openingJumpSeq,
                                jump = jump,
                                onJumpHandled = vm::onJumpHandled,
                                newestKey = state.newestLocalId,
                                scrolledToBottom = vm.scrolledToBottom,
                                // The rows' own flag, so the list never scrolls on a flag a
                                // frame ahead of the rows it speaks for.
                                paging = TranscriptPaging(vm::loadOlder, vm::loadNewer, state.windowed, vm::releaseCeiling),
                                modifier = Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                                    listTop = it.positionInWindow().y.roundToInt()
                                },
                                noticeHeight = { noticeHeight },
                            ) { row, maxBubbleWidth, flash ->
                                ConversationRow(vm, row, maxBubbleWidth, flash, selection, barHost, onViewImage, mayReply)
                            }
                        }
                        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).notice { noticeHeight = it })
                    }

                    ConversationControls(vm, state, onComposerFocus, onOpenAcknowledgements)
                }
            }
        }
    }
    pickerFor?.let { localId -> ReactionPickerFor(vm, localId) { pickerFor = null } }
}

@Composable
private fun HeaderOrBar(selection: Set<String>, header: @Composable () -> Unit, bar: @Composable (Set<String>) -> Unit) {
    AnimatedContent(
        selection.takeIf {
            it.isNotEmpty()
        },
        Modifier.testTag(HeaderTags.HEADER),
        contentKey = { it != null },
        label = "header",
    ) {
        if (it == null) header() else bar(it)
    }
}

/** The screen, with the media preview over it while a visual draft is open. */
@Composable
private fun WithPreview(vm: ConversationViewModel, state: ConversationUi, content: @Composable () -> Unit) {
    val media by vm.media.collectAsState()
    val covered = media.previewed() != null
    Box(Modifier.fillMaxSize()) {
        Box(if (covered) Modifier.clearAndSetSemantics {} else Modifier) { content() }
        ConversationPreview(vm, state)
    }
}

@Composable
private fun ConversationPreview(vm: ConversationViewModel, state: ConversationUi) {
    val media by vm.media.collectAsState()
    val draft = media.previewed() ?: return
    val name = if (state.savedMessages) stringResource(Res.string.saved_messages) else state.title.orEmpty()
    val canAdd = requestAffordances(
        request = state.request,
        pending = state.pending,
        isGroup = state.isGroup,
        hasPeer = state.peerUserId != null,
    ).attachments
    MediaPreview(vm.composerMedia, draft, name, canAdd)
}

/** The reaction bar's "+": any emoji, for [localId], and selection ends with the pick. */
@Composable
private fun ReactionPickerFor(vm: ConversationViewModel, localId: String, onDone: () -> Unit) = ReactionPickerSheet(
    picker = vm.emojiPicker,
    onPick = { emoji ->
        vm.react(localId, emoji)
        vm.clearSelection()
        onDone()
    },
    onDismiss = onDone,
)

/**
 * One transcript row of the conversation, with the ViewModel's callbacks wired in: the bubble,
 * its media resolvers, its actions, its part in the [selection] and a jump's flash.
 */
@Composable
private fun ConversationRow(
    vm: ConversationViewModel,
    row: TranscriptRow,
    maxBubbleWidth: Dp,
    flash: (() -> Float)?,
    selection: Set<String>,
    bar: ReactionBarHost?,
    onViewImage: (String) -> Unit,
    mayReply: Boolean,
) {
    val progress = vm.progress.collectAsState()
    val playback = vm.playback.collectAsState()
    val bubble = row.bubble
    val current = rememberUpdatedState(bubble)
    val id = bubble.localId
    val album = row.album
    val media = remember(vm, id, album != null, progress, playback, onViewImage) {
        val member = { b: Bubble -> conversationMedia(vm, { b }, progress, playback, onViewImage) }
        val own = conversationMedia(vm, { current.value }, progress, playback, onViewImage)
        if (album != null) own.copy(member = member) else own
    }
    val acked = bubble.serverId != null
    val actions = remember(vm, id, mayReply, acked) { conversationActions(vm, id, { current.value }, mayReply, acked) }
    if (album != null) {
        val ids = remember(album) { album.map { it.localId } }
        val selected = ids.all { it in selection }
        BubbleRow(
            row = row,
            maxBubbleWidth = maxBubbleWidth,
            media = media,
            onRetry = { vm.retry(id) },
            actions = actions,
            selection = RowSelection(
                selected = selected,
                active = selection.isNotEmpty(),
                toggle = remember(vm, ids, selected) { if (selected) ({ ids.forEach(vm::toggleSelect) }) else ({ vm.selectAll(ids) }) },
            ),
        )
        return
    }
    BubbleRow(
        row = row,
        maxBubbleWidth = maxBubbleWidth,
        media = media,
        onRetry = { vm.retry(id) },
        actions = actions,
        selection = RowSelection(
            selected = id in selection,
            active = selection.isNotEmpty(),
            toggle = { vm.toggleSelect(id) },
        ),
        anchored = {
            if (bar != null && selection.size == 1 && id in selection) {
                ReactionBar(
                    mine = current.value.reactions.firstOrNull { it.mine }?.emoji,
                    topPx = bar.topPx,
                    onPick = { emoji ->
                        vm.react(id, emoji)
                        vm.clearSelection()
                    },
                    onMore = { bar.onMore(id) },
                )
            }
        },
        // A jump's target flashes, fading over 1.2 seconds, read while drawing.
        highlight = flash,
    )
}

/** The notice host's tag, and its height for the ⌄ it lifts. */
private fun Modifier.notice(onHeight: (Int) -> Unit): Modifier = testTag(TranscriptTags.NOTICE).onSizeChanged { onHeight(it.height) }

/**
 * One bubble's media wiring in the conversation, reading the bubble through [bubble] so a
 * remembered one acts on the current row. Progress and playback are held, not read: only the
 * attachment that shows a value reads it.
 */
private fun conversationMedia(
    vm: ConversationViewModel,
    bubble: () -> Bubble,
    progress: State<Map<String, TransferProgress>>,
    playback: State<AudioPlayback?>,
    onViewImage: (String) -> Unit,
): BubbleMedia = BubbleMedia(
    transfer = { bubble().transferFraction(progress.value) },
    playback = { playback.value },
    stickerPath = vm::stickerPath,
    stickerThumbPath = vm::stickerThumbPath,
    onOpen = { vm.open(bubble(), onViewImage) },
    onNeedThumbnail = { vm.ensureThumbnail(bubble().localId) },
    onEnsureAnimated = { vm.ensureAnimated(bubble().localId) },
    onLocalFileMissing = { vm.localFileMissing(bubble().localId) },
    decode = vm::decodeImage,
    onShare = { vm.share(bubble()) },
    onNeedQuoteThumbnail = vm::ensureThumbnail,
)

/**
 * `conversation.draft` in both directions — the read half of which was missing.
 *
 * Seed, then save, and never save from a field the user has not touched. The composer wrote
 * the draft on a debounce and nothing ever read it back, so opening a conversation ran that
 * debounce over an EMPTY field half a second later and cleared the stored draft: the chat-list
 * row showed the draft prefix, the user re-opened the chat to finish the sentence, and it was
 * gone by no action of theirs. Both halves are needed — seeding alone still leaves the
 * untouched field authoritative in the window before the row arrives, and the guard alone
 * leaves the draft stored but unreachable.
 *
 * Extracted from [ConversationScreen] rather than written inline because that composable is at
 * detekt's length and complexity ceilings, and because the two effects are one idea: this
 * screen's half of one column.
 */
@Composable
private fun DraftEffects(vm: ConversationViewModel, stored: String?, edited: Boolean, focused: Boolean, onSeed: (String) -> Unit) {
    val composerText = vm.composer.text.toString()
    /*
     * Keyed on [stored] ALONE, and not on [focused]: re-running this on the blur edge would
     * publish the row over a field whose own save has not landed yet (the local write is on
     * [DraftSync.SAVE_QUIET_MS]), which would delete the words the blur was supposed to keep.
     * The current focus is read when the row moves, which is the only instant it decides
     * anything.
     */
    LaunchedEffect(stored) {
        // This screen's own save coming back is nothing to do: it can reach the screen after
        // Send has emptied the field, and the empty field then took the sent line back as a
        // draft.
        if (stored == vm.ownDraft) return@LaunchedEffect
        val seed = composerSeedFor(stored, vm.composer.text.toString(), focused) ?: return@LaunchedEffect
        onSeed(seed)
    }
    LaunchedEffect(composerText, edited) {
        if (!edited) return@LaunchedEffect
        DraftSync.afterKeystroke(save = { vm.saveDraft(composerText) }, push = { vm.pushDraft() })
    }
    /*
     * Focus is released on the way out because `onFocusChanged` does not reliably fire for a
     * field that is disposed while focused — and a stale claim is not harmless: it is the
     * input that makes `DraftSync.decide` refuse to apply or clear anything for this
     * conversation, so a leak would leave the user's other handset unable to reach this one
     * until the process died. Registration happens at the field itself (see `ComposerBar`),
     * which is the only place that knows.
     */
    DisposableEffect(Unit) { onDispose { vm.composerFocus(false) } }
}

/**
 * What one bubble in the conversation may do by itself — the transcript's half of
 * [BubbleActions].
 */
private fun conversationActions(
    vm: ConversationViewModel,
    id: String,
    bubble: () -> Bubble,
    mayReply: Boolean,
    acked: Boolean,
): BubbleActions = BubbleActions(
    react = { emoji -> vm.react(id, emoji) },
    // No composer, no reply: a null reply removes the swipe and TalkBack's Reply.
    reply = if (mayReply) {
        { vm.replyTo(bubble()) }
    } else {
        null
    },
    delete = { vm.deleteMessage(id) },
    vote = if (acked) { b, index -> vm.vote(b, index) } else null,
    openLocation = { location -> vm.openLocation(location) },
    jumpToQuote = { serverId -> vm.jumpToServerId(serverId) },
    openReactions = { vm.openReactions(id) },
)

@Composable
private fun ConversationControls(
    vm: ConversationViewModel,
    state: ConversationUi,
    onComposerFocus: (Boolean) -> Unit,
    onOpenAcknowledgements: (() -> Unit)? = null,
) {
    val media by vm.media.collectAsState()
    val editing by vm.editing.collectAsState()
    val scheduled by vm.scheduled.collectAsState()
    val scheduleSheet by vm.scheduleSheet.collectAsState()
    val originalQuality by vm.originalQuality.collectAsState()
    val forwarding by vm.forwarding.collectAsState()
    val info by vm.info.collectAsState()
    val reporting by vm.reporting.collectAsState()
    val reactions by vm.reactionsSheet.collectAsState()
    val selectText by vm.selectText.collectAsState()
    // The composer's field; choosing Reply or Edit focuses it from the composer itself, which
    // knows when a kept voice note owns the row.
    val composerFocus = remember { FocusRequester() }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Column(Modifier.background(MaterialTheme.colorScheme.background).semantics { isTraversalGroup = true }) {
            val composerBlank by remember(vm) { derivedStateOf { vm.composer.text.isBlank() } }
            MediaSheet(media, vm.composerMedia, voiceInPill = composerBlank && editing == null)

            // The reply's quote and the edit sit inside the composer's pill now.

            ScheduledStripBar(scheduled, vm)
            if (scheduleSheet) ScheduleSheet(vm) { vm.composer.clearText() }

            if (forwarding != null) ForwardSheet(vm)

            // Message info, on the picker's own terms: a separate gesture that completes and
            // closes, so a sheet rather than a strip. Null is closed — the ViewModel holds one
            // open sheet at a time, so a second Message info replaces the first rather than
            // stacking a report on top of another message's.
            info?.let { MessageInfoSheet(it, vm) }

            // Select text, opened from the bar, which is gone by the time it shows.
            selectText?.let { SelectTextSheet(it, vm::closeSelectText) }

            // Who reacted, opened from a pill; held by the ViewModel for the same reason.
            reactions?.let { sheet ->
                LaunchedEffect(sheet.unresolvedUserIds) { vm.resolveProfiles(sheet.unresolvedUserIds) }
                if (sheet.reactors.isEmpty()) {
                    LaunchedEffect(Unit) { vm.closeReactions() }
                } else {
                    ReactionsSheetView(sheet, vm::removeMyReaction, vm::closeReactions)
                }
            }

            reporting?.let { target ->
                ReportSheet(
                    target = target,
                    onSubmit = { reason, note -> vm.report(target.userId, reason, note, target.messageId) },
                    onBlock = { vm.setBlocked(target.userId, blocked = true) },
                    onDismiss = vm::closeReport,
                )
            }

            val blockedPeer = state.peerUserId?.takeIf { state.blocked }
            val canSend by vm.canSend.collectAsState()
            if (blockedPeer != null) {
                BlockedComposer(vm, blockedPeer)
            } else if (!canSend) {
                AnnouncementNotice()
            } else if (media.previewed() == null) {
                // Under the preview the composer is not drawn: its caption is the one field.
                ComposerBar(
                    vm = vm,
                    onComposerFocus = onComposerFocus,
                    media = media,
                    originalQuality = originalQuality,
                    attachments = requestAffordances(
                        request = state.request,
                        pending = state.pending,
                        isGroup = state.isGroup,
                        hasPeer = state.peerUserId != null,
                    ).attachments,
                    onSent = { vm.composer.clearText() },
                    onOpenAcknowledgements = onOpenAcknowledgements,
                    focus = composerFocus,
                )
            }
        }
    }
}

/**
 * What stands where the composer stands in an announcement group: the reason, and no control —
 * unlike a block, this is not the reader's to undo. An admin never sees it, because the same
 * predicate the server's send statement carries decides this one.
 */
@Composable
internal fun AnnouncementNotice() {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(Res.string.composer_admins_only),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * What stands where the composer stands for a blocked peer: the reason, and the one control
 * that undoes it.
 */
@Composable
private fun BlockedComposer(vm: ConversationViewModel, peerUserId: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(Res.string.you_blocked_this_person),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton({ vm.setBlocked(peerUserId, blocked = false) }) {
            Text(stringResource(Res.string.action_unblock), style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** The request banner: who is asking, and the two answers. */
@Composable
private fun RequestBanner(vm: ConversationViewModel, state: ConversationUi) {
    var confirmBlock by remember { mutableStateOf(false) }
    val peer = state.peerUserId

    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(state.peerDeleted, state.title, state.avatarUrl)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        tombstoneName(state.peerDeleted, state.title.orEmpty().ifBlank { stringResource(Res.string.this_person) }),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    state.peerUsername?.let {
                        Text(
                            "@$it",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(Res.string.request_wants_to_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (peer != null) {
                    TextButton({ confirmBlock = true }) {
                        Text(stringResource(Res.string.action_block), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(vm::acceptRequest) { Text(stringResource(Res.string.action_accept_request)) }
            }
        }
    }
    ListDivider()

    if (confirmBlock && peer != null) {
        BlockConfirmDialog(
            // `tombstoneName`: see the identical fix at [ConversationMenu]'s own
            // `BlockConfirmDialog` call.
            name = tombstoneName(state.peerDeleted, state.title.orEmpty()),
            onConfirm = {
                confirmBlock = false
                vm.setBlocked(peer, blocked = true)
            },
            onDismiss = { confirmBlock = false },
        )
    }
}

@Composable
private fun PendingNotice() {
    Text(
        stringResource(Res.string.request_pending_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
internal fun ConversationTopBar(
    vm: ConversationViewModel,
    state: ConversationUi,
    onBack: () -> Unit,
    onOpenMembers: () -> Unit,
    onOpenGallery: () -> Unit = {},
) {
    val callable = requestAffordances(state.request, state.pending, state.isGroup, state.peerUserId != null).calls
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
        Row(
            // The selection bar's height, at least: a large font may grow it.
            Modifier.fillMaxWidth().heightIn(min = HEADER_HEIGHT).padding(start = 2.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.cd_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            // Saved Messages has no peer and so no title: it is named, as the chat list names
            // it.
            val title = if (state.savedMessages) {
                stringResource(Res.string.saved_messages)
            } else {
                tombstoneName(state.peerDeleted, state.title.orEmpty())
            }
            if (state.loading && state.title == null && !state.savedMessages) {
                Box(Modifier.size(AVATAR_SIZE).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape))
            } else {
                Avatar(state.peerDeleted, if (state.savedMessages) title else state.title, state.avatarUrl)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The timer badge: one glyph while the timer is on, before the title so a
                    // long name's ellipsis cannot swallow it. State, not an action — the
                    // setting lives in the overflow menu, where authorisation gates it.
                    if (state.disappearSeconds != null) {
                        Text("⏳", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        // A title is at most 120 code points and renders on ONE line — which
                        // is why the server rejects line breaks rather than collapsing them.
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val presence by vm.presence.collectAsState()
                val threadState by vm.threadState.collectAsState()
                val line = headerLine(state, presence, rememberConnectionTitle(threadState))
                val now = remember(line) { Clock.System.now().toEpochMilliseconds() }
                val subtitle = headerLineText(line, state.isGroup, now, TimeZone.currentSystemDefault())
                if (subtitle.isNotEmpty()) {
                    HeaderSubtitle(
                        subtitle,
                        if (line is HeaderLine.Typing) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (callable) {
                IconButton(onClick = { vm.placeCall(video = true) }) {
                    Icon(
                        Icons.Filled.Videocam,
                        contentDescription = stringResource(Res.string.call_cd_video_call),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                IconButton(onClick = { vm.placeCall() }) {
                    Icon(
                        Icons.Filled.Phone,
                        contentDescription = stringResource(Res.string.call_cd_voice_call),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            ConversationMenu(vm, state, onOpenMembers, onOpenGallery)
        }
    }
}

@Composable
private fun ConversationMenu(vm: ConversationViewModel, state: ConversationUi, onOpenMembers: () -> Unit, onOpenGallery: () -> Unit = {}) {
    // The timer shares the pin's authorisation exactly, so it shares the pin's mirrored gate —
    // one flow, two affordances, no second rule to drift.
    val canSetTimer by vm.canPin.collectAsState()
    val locked by vm.locked.collectAsState()
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var confirmBlock by remember { mutableStateOf(false) }
    var wallpaperSheet by remember { mutableStateOf(false) }
    var exportSheet by remember { mutableStateOf(false) }
    var disappearSheet by remember { mutableStateOf(false) }

    IconButton(onClick = { menu = true }) {
        Icon(
            Icons.Filled.MoreVert,
            contentDescription = stringResource(Res.string.cd_more_options),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    DropdownMenu(menu, { menu = false }) {
        if (state.isGroup) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.section_members)) },
                onClick = {
                    menu = false
                    onOpenMembers()
                },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(Res.string.section_media_files)) },
            onClick = {
                menu = false
                onOpenGallery()
            },
        )
        // The route into the platform's own settings for THIS conversation. The channel is
        // minted here and only here — never on first message and never for conversations
        // generally — and the app presents no sound, importance or vibration control of its
        // own, exactly as it presents none for a category.
        DropdownMenuItem(
            text = { Text(stringResource(Res.string.action_custom_notification_tone)) },
            onClick = {
                menu = false
                vm.customiseNotifications()
            },
        )
        // The per-conversation background, beside the per-chat tone deliberately: those are
        // the product's two per-conversation *presentation* choices, and putting them one row
        // apart means a user looking for either finds both. Every conversation type can carry
        // one — a background is about this screen, not about who is on the other end of it.
        DropdownMenuItem(
            text = { Text(stringResource(Res.string.action_wallpaper)) },
            onClick = {
                menu = false
                wallpaperSheet = true
            },
        )
        /*
         * The disappearing timer, under the pin's affordance gate: either side of a DM, admins
         * in a group — the same mirrored `canPin` flow, so the entry is never drawn where the
         * server would answer 404.
         */
        if (canSetTimer) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.action_disappearing)) },
                onClick = {
                    menu = false
                    disappearSheet = true
                },
            )
        }
        // Export. In the overflow rather than on the bar, on `ChatListHeader`'s rule: an
        // occasional destination does not earn a fixed affordance on a surface the user looks
        // at constantly.
        DropdownMenuItem(
            text = { Text(stringResource(Res.string.export_chat)) },
            onClick = {
                menu = false
                exportSheet = true
            },
        )
        ChatLockMenuItem(locked, vm.lockAvailable) {
            menu = false
            scope.launch { vm.setLocked(!locked) }
        }
        state.peerUserId?.let { peerId ->
            val reportName = tombstoneName(state.peerDeleted, state.title.orEmpty().ifBlank { peerId })
        /*
         * Report, directly above Block and DM-only.
         *
         * Above it because the two are the pair a user reaches this menu for when something has
         * gone wrong, and because the sheet's own last step offers Block — so the order on
         * screen is the order of the gesture. DM-only for the reason Block is: a report names a
         * person, and a group's menu has no single person in it; a group member is reported
         * from their own row on the member list, where there is one.
         */
            DropdownMenuItem(
                text = {
                    Text(
                        state.peerUsername
                            ?.let { stringResource(Res.string.action_report_handle, it) }
                            ?: stringResource(Res.string.action_report),
                    )
                },
                onClick = {
                    menu = false
                    vm.openReport(ReportTarget(userId = peerId, name = reportName))
                },
            )
            DropdownMenuItem(
                text = { Text(if (state.blocked) stringResource(Res.string.action_unblock) else stringResource(Res.string.action_block)) },
                onClick = {
                    menu = false
                    if (state.blocked) vm.setBlocked(peerId, blocked = false) else confirmBlock = true
                },
            )
        }
    }

    if (exportSheet) ExportSheet(vm) { exportSheet = false }

    if (disappearSheet) {
        DisappearSheet(
            current = state.disappearSeconds,
            onPick = { vm.setDisappearTimer(it) },
        ) { disappearSheet = false }
    }

    if (wallpaperSheet) {
        // `state.wallpaperId` is the raw OVERRIDE rather than the resolved option, so a
        // conversation drawn on the device default correctly shows "None" as chosen: the cell
        // states what this conversation decides, not what it happens to look like.
        WallpaperSheet(
            title = stringResource(Res.string.wallpaper_chat_title),
            note = stringResource(Res.string.wallpaper_note),
            selectedId = state.wallpaperId,
            onPick = vm::setWallpaper,
        ) { wallpaperSheet = false }
    }

    val peer = state.peerUserId
    if (confirmBlock && peer != null) {
        BlockConfirmDialog(
            name = tombstoneName(state.peerDeleted, state.title.orEmpty()),
            onConfirm = {
                confirmBlock = false
                vm.setBlocked(peer, blocked = true)
            },
            onDismiss = { confirmBlock = false },
        )
    }
}

/**
 * The block confirmation, one composable and two call sites (this menu, and the request
 * banner).
 *
 * Messages stop being exchanged in this conversation in both directions — a block stops the
 * blocker sending too, because a control that silences one direction and leaves the other open
 * is one whose effect a user cannot predict — and shared groups are unaffected.
 */
@Composable
private fun BlockConfirmDialog(name: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    Res.string.block_confirm_title,
                    name.orEmpty().ifBlank { stringResource(Res.string.this_person) },
                ),
            )
        },
        text = { Text(stringResource(Res.string.block_confirm_body)) },
        confirmButton = {
            TextButton(onConfirm) { Text(stringResource(Res.string.action_block), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** The export sheet: with media, or without. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExportSheet(vm: ConversationViewModel, onDismiss: () -> Unit) {
    val exporting by vm.exporting.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(stringResource(Res.string.export_chat), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(Res.string.export_chat_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 14.dp),
            )
            if (exporting) {
                Text(stringResource(Res.string.export_preparing), style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    onClick = {
                        vm.cancelExport()
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(Res.string.cancel)) }
            } else {
                Button(
                    onClick = {
                        vm.export(includeMedia = true)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(Res.string.action_include_media)) }
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = {
                        vm.export(includeMedia = false)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(Res.string.action_text_only)) }
            }
        }
    }
}

/**
 * A stop list as a paint — the one place the solid/gradient distinction is resolved, and
 * therefore the only place it exists.
 *
 * A one-element list becomes a [SolidColor], two or more a vertical ramp, and every call site
 * hands a `Brush` to `Modifier.background` without asking which it got.
 * `Brush.verticalGradient` is not given a one-element list anywhere, which matters because it
 * requires two.
 */
internal fun wallpaperBrush(stops: List<Color>): Brush = if (stops.size == 1) SolidColor(stops.first()) else Brush.verticalGradient(stops)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DisappearSheet(current: Long?, onPick: (Long?) -> Unit, onDismiss: () -> Unit) {
    // The offered three plus Off — the server's enum, and nothing else: a free-form duration
    // is a support burden neither yardstick offers either.
    val options = listOf(
        null to Res.string.disappear_off,
        86_400L to Res.string.disappear_24h,
        604_800L to Res.string.disappear_7d,
        7_776_000L to Res.string.disappear_90d,
    )
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(stringResource(Res.string.action_disappearing), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(Res.string.disappear_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
            )
            options.forEach { (seconds, label) ->
                Row(
                    Modifier.fillMaxWidth().clickable {
                        onPick(seconds)
                        onDismiss()
                    }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = current == seconds, onClick = null)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

/**
 * The background chooser, shared by both entry points: the global default in Settings and the
 * per-conversation override in the conversation's own menu.
 *
 * A curated set and a "None" cell, and nothing else.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WallpaperSheet(title: String, note: String, selectedId: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(
                note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 14.dp),
            )
            // `null` first: "no background" is the initial state at both levels and is where a
            // user goes to undo, so it is the first thing they can reach rather than the last.
            (listOf(null) + SkeinWallpapers.ALL).chunked(WALLPAPER_COLUMNS).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { option ->
                        WallpaperCell(option, darkTheme, option?.id == selectedId, Modifier.weight(1f)) {
                            onPick(option?.id)
                            onDismiss()
                        }
                    }
                    repeat(WALLPAPER_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

/**
 * One swatch: the option as this device will draw it, a sent bubble on it, and its name.
 */
@Composable
private fun WallpaperCell(option: SkeinWallpaper?, darkTheme: Boolean, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val stops = option?.stopsFor(darkTheme)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(WALLPAPER_CELL_RATIO)
                .clip(MaterialTheme.shapes.medium)
                .background(wallpaperBrush(stops ?: listOf(MaterialTheme.colorScheme.background)))
                .border(
                    BorderStroke(
                        if (selected) 2.dp else 1.dp,
                        if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                    ),
                    MaterialTheme.shapes.medium,
                )
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.fillMaxWidth(WALLPAPER_CELL_BUBBLE)
                    .height(12.dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(if (darkTheme) SkeinBubbleColors.Dark.mineFill else SkeinBubbleColors.Light.mineFill),
            )
        }
        Text(
            option?.let { stringResource(it.label) } ?: stringResource(Res.string.wallpaper_none),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private const val WALLPAPER_COLUMNS = 4
private const val WALLPAPER_CELL_RATIO = 0.72f
private const val WALLPAPER_CELL_BUBBLE = 0.62f

@Composable
private fun ScheduledStripBar(rows: List<ScheduledStrip>, vm: ConversationViewModel) {
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp)) {
        rows.forEach { row ->
            val failed = row.outbox_state == "failed"
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "◷ ${formatScheduledAt(row.scheduled_at)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        // One ellipsised line with no styling on it, so no markers on it
                        // either — the same rule and the same function as the chat-list
                        // preview, on what is about to become one of those rows.
                        isolateLinks(Markdown.plain(row.body.orEmpty())),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (failed) {
                        Text(
                            stringResource(Res.string.scheduled_not_sent),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (row.outbox_state != null) {
                        Text(
                            stringResource(Res.string.scheduled_queued),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton({ vm.cancelScheduled(row.local_id) }) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(Res.string.cd_cancel_scheduled_message),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The schedule sheet.
 *
 * Bounded by `min_lead_seconds` and `max_horizon_days` before any request exists, so a server
 * `422` is unreachable from a correct client rather than merely unlikely — the rule
 * `skein.search`'s config comment states. [ScheduleBounds] holds both numbers once, and both
 * the offered offsets and the confirm button read them, so the picker cannot offer a time the
 * guard would refuse.
 */
@Composable
private fun ScheduleSheet(vm: ConversationViewModel, onScheduled: () -> Unit) {
    val body = vm.composer.text.toString()
    var minutes by remember { mutableStateOf("60") }
    val now = vm.nowMillis()
    val chosen = ScheduleBounds.toMinute(now + (minutes.toLongOrNull() ?: 0L) * ScheduleBounds.MINUTE_MS)
    val refusal = vm.refusalFor(chosen)

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.send_later), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            IconButton(vm::dismissScheduleSheet) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(Res.string.cd_cancel_scheduling),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SkeinField(
                minutes,
                { minutes = it.filter(Char::isDigit).take(MINUTES_FIELD_MAX) },
                stringResource(Res.string.placeholder_minutes_from_now),
                Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                { vm.schedule(body, chosen) { onScheduled() } },
                enabled = refusal == null && body.isNotBlank(),
            ) { Text(stringResource(Res.string.action_schedule)) }
        }
        Text(
            when (refusal) {
                // The floor's reason, said in the user's terms rather than as a rule number:
                // the promoter's resolution IS a minute, so anything under one would sit in
                // this strip past its own stated time, which every user reads as failure.
                ScheduleRefusal.TooSoon -> stringResource(Res.string.schedule_refusal_too_soon)

                ScheduleRefusal.TooFar -> stringResource(Res.string.schedule_refusal_too_far)

                null -> stringResource(Res.string.schedule_sends_at, formatScheduledAt(chosen))
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (refusal == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * Six digits of minutes covers the 365-day horizon and refuses a paste that would overflow the
 * `Long` before [ScheduleBounds] ever sees it.
 */
private const val MINUTES_FIELD_MAX = 6

/**
 * The forward destination picker.
 *
 * The list is the local `chatList` statement, unfiltered — the device holds every conversation
 * this account is in, so there is nothing to fetch, nothing to page and no empty state that
 * might mean "still loading" rather than "you have no conversations". The ordering is the chat
 * list's own, so "recent" needs no second definition and cannot drift from the list the user
 * was reading one screen ago. Rows wear the same spool [Avatar] and the same `display_title`
 * the chat list resolves in SQL, for the same reason: this is that list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ForwardSheet(vm: ConversationViewModel) {
    val conversations by vm.forwardConversations.collectAsState()
    val chosen by vm.forwardTo.collectAsState()
    val full = chosen.size >= MessageRepository.MAX_FORWARD_DESTINATIONS

    ModalBottomSheet(onDismissRequest = vm::cancelForward) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.forward_to), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                FilledTonalButton(vm::confirmForward, enabled = chosen.isNotEmpty()) { Text(stringResource(Res.string.action_send)) }
            }
            // The cap, explained inline and BEFORE it bites — a refusal a user meets with no
            // stated rule reads as a broken tap.
            Text(
                if (full) {
                    stringResource(Res.string.forward_limit_reached)
                } else {
                    stringResource(Res.string.forward_limit_hint, MessageRepository.MAX_FORWARD_DESTINATIONS)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (full) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
            LazyColumn(Modifier.fillMaxWidth()) {
                items(conversations, key = { it.id }) { row ->
                    ForwardRow(
                        row = row,
                        selected = row.id in chosen,
                        // Hidden affordances are this file's rule for actions that cannot
                        // work; a row that is merely *currently* unavailable is different — it
                        // becomes available again the moment something is deselected, so it
                        // stays drawn and goes quiet instead of vanishing and reappearing
                        // under the finger.
                        enabled = row.id in chosen || !full,
                        onToggle = { vm.toggleForwardTarget(row.id) },
                    )
                }
            }
        }
    }
}

/**
 * Whether [ReportSheet]'s Report button is live — one pure rule, and the reason it is a
 * function is that the browser has the identical one.
 *
 * `Report.tsx` disables its submit on `busy || reason === null` and refuses to send without a
 * reason in as many words. The phone pre-selected `spam` and enabled the button on `!busy`
 * alone, so a reporter who typed a note about harassment and tapped Report without noticing
 * the ticked first radio filed `spam` — and `reason` is the one structured field
 * `skein:reports` sorts on, so the operator mis-sorts it and the reporter never learns they
 * filed something other than what their note says.
 *
 * @param reason the reason the reporter picked, or null while they have picked none.
 */
internal fun reportSubmittable(reason: String?, busy: Boolean): Boolean = !busy && reason != null

/**
 * The report sheet: a reason from the closed set, an optional note, and — once it is filed —
 * the offer to block.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReportSheet(target: ReportTarget, onSubmit: suspend (String, String?) -> Long?, onBlock: () -> Unit, onDismiss: () -> Unit) {
    // Nullable, and the button below is gated on it — see the docblock. A pre-selected reason
    // is a reason nobody chose.
    var reason by remember(target) { mutableStateOf<String?>(null) }
    var note by remember(target) { mutableStateOf("") }
    var busy by remember(target) { mutableStateOf(false) }
    // The server's report id once it has one, which is also the "filed" state: the sheet shows
    // the block offer exactly when it has a number to print, so the two cannot come apart.
    var filed by remember(target) { mutableStateOf<Long?>(null) }
    var failed by remember(target) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(
                if (target.messageId != null) {
                    stringResource(Res.string.report_message_title)
                } else {
                    stringResource(Res.string.report_user_title, target.name)
                },
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(Res.string.report_note_privacy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            val id = filed
            if (id != null) {
                Text(stringResource(Res.string.report_filed, id.toString()), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(Res.string.report_block_offer),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onDismiss) { Text(stringResource(Res.string.action_not_now)) }
                    TextButton({
                        onBlock()
                        onDismiss()
                    }) { Text(stringResource(Res.string.action_block), color = MaterialTheme.colorScheme.error) }
                }
                return@Column
            }

            REPORT_REASONS.forEach { option ->
                ReportReasonRow(option, selected = option == reason, enabled = !busy) { reason = option }
            }
            Spacer(Modifier.height(8.dp))
            SkeinField(note, { note = it.take(REPORT_NOTE_MAX) }, stringResource(Res.string.label_report_note), Modifier.fillMaxWidth())
            if (failed) {
                Text(
                    stringResource(Res.string.report_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onDismiss, enabled = !busy) { Text(stringResource(Res.string.cancel)) }
                TextButton(
                    {
                        // Non-null by the `enabled` gate below; read once rather than re-read
                        // inside the coroutine, where the state could have moved.
                        val chosen = reason
                        if (chosen != null) {
                            busy = true
                            failed = false
                            scope.launch {
                                val filedId = onSubmit(chosen, note.ifBlank { null })
                                busy = false
                                if (filedId == null) failed = true else filed = filedId
                            }
                        }
                    },
                    enabled = reportSubmittable(reason, busy),
                ) { Text(stringResource(Res.string.action_report), color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

/**
 * One reason in [ReportSheet]'s closed set — the label is drawn here and the VALUE sent is the
 * server's own word, so a translation can never change what is filed.
 */
@Composable
private fun ReportReasonRow(reason: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onSelect).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(reportReasonLabel(reason), style = MaterialTheme.typography.bodyLarge)
    }
}

/** A reason's label, in the reader's language. */
@Composable
private fun reportReasonLabel(reason: String): String = when (reason) {
    "spam" -> stringResource(Res.string.report_reason_spam)
    "harassment" -> stringResource(Res.string.report_reason_harassment)
    else -> stringResource(Res.string.report_reason_other)
}

/**
 * The message-info sheet: who has read this message of yours, and who merely has it.
 *
 * A snapshot, fetched on open and never polled. A sheet is a picture of a moment; a
 * live-updating list of five hundred rows would be a subscription to the busiest per-second
 * fact in the system to animate something nobody is watching.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageInfoSheet(ui: MessageInfoUi, vm: ConversationViewModel) {
    ModalBottomSheet(onDismissRequest = vm::closeInfo) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                stringResource(Res.string.message_info),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            when {
                ui.loading -> Text(
                    stringResource(Res.string.checking),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )

                ui.failed -> Row(
                    Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.message_info_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(vm::retryInfo) { Text(stringResource(Res.string.retry)) }
                }

                ui.nobodyYet -> Text(
                    stringResource(Res.string.message_info_nobody_yet),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )

                else -> LazyColumn(Modifier.fillMaxWidth()) {
                    // Read first: it is the stronger fact and the one a user opened this for.
                    // A heading with nobody under it is omitted rather than drawn empty.
                    if (ui.read.isNotEmpty()) {
                        item { SearchSectionHeader(stringResource(Res.string.section_read)) }
                        items(ui.read, key = { "r:${it.userId}" }) { InfoRecipientRow(it) }
                    }
                    if (ui.delivered.isNotEmpty()) {
                        item { SearchSectionHeader(stringResource(Res.string.section_delivered)) }
                        items(ui.delivered, key = { "d:${it.userId}" }) { InfoRecipientRow(it) }
                    }
                }
            }
        }
    }
}

/**
 * One person in the sheet: the product's own [Avatar], their display name, and — on a Read row
 * only — when they read it.
 *
 * A null name renders the monogram and nothing else, on the transcript's rule: a name that is
 * not held yet is fetched and fills in place, never rendered as "Someone". The avatar still
 * identifies the row in the meantime, which is why this list is usable before the batched `GET
 * /users?ids=` the ViewModel fires has come back.
 */
@Composable
private fun InfoRecipientRow(recipient: InfoRecipient) {
    val name = tombstoneName(recipient.deleted, recipient.name ?: recipient.userId)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(recipient.deleted, name, recipient.avatarUrl)
        Spacer(Modifier.width(14.dp))
        Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        recipient.readAtText?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * One destination line: the chat list's own avatar and title, plus whether it is chosen.
 */
@Composable
private fun ForwardRow(row: ChatList, selected: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val deleted = row.display_deleted == 1L
    val name = chatTitle(row)
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(deleted, name, row.display_avatar_url)
        Spacer(Modifier.width(14.dp))
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
            modifier = Modifier.weight(1f),
        )
        // The tick is the whole selection indicator — the same "the colour IS the state" rule
        // the unread badge and the mute indicator already follow, rather than a second widget.
        if (selected) {
            Text("✓", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * An instant as the local calendar renders it, to the minute.
 *
 * Local zone rather than UTC because the user picked a wall-clock time; minute granularity
 * because that is the promoter's resolution, and a seconds field would advertise a precision
 * the promotion window does not have.
 */
internal fun formatScheduledAt(millis: Long): String {
    val at = Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.currentSystemDefault())
    val hour = at.hour.toString().padStart(2, '0')
    val minute = at.minute.toString().padStart(2, '0')
    val month = at.month.number.toString().padStart(2, '0')
    val day = at.day.toString().padStart(2, '0')
    return "$day/$month $hour:$minute"
}

@Composable
private fun CatchingUpNote(visible: Boolean) {
    if (!visible) return
    Text(
        STILL_CATCHING_UP,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
internal fun HeaderSubtitle(text: String, color: Color, onTextLayout: (TextLayoutResult) -> Unit = {}) {
    val still = rememberMotionStill()
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = if (still) Int.MAX_VALUE else 1,
        overflow = TextOverflow.Clip,
        onTextLayout = onTextLayout,
        modifier = if (still) Modifier else Modifier.basicMarquee(),
    )
}
