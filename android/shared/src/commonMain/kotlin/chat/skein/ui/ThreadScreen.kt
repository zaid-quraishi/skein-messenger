package chat.skein.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.unit.dp
import chat.skein.resources.*
import chat.skein.resources.Res
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.datetime.number
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * The thread: a root message and its direct replies, ascending.
 *
 * A filtered view over rows this device already holds, which is what every absence here is
 * about. There is no `LaunchedEffect` fetching anything on open, no `loadOlder`, no scroll
 * restoration against a first-unread marker, no `onRead` — the thread holds no cursor, no
 * watermark, no unread count and no notification of its own, and reading it advances the
 * ordinary watermark by the ordinary rule, which the conversation screen it was opened from has
 * already applied. A second call here would be a second mechanism for one number.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
fun ThreadScreen(vm: ThreadViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsState()
    val media by vm.composerMedia.media.collectAsState()
    val gate by vm.gate.collectAsState()
    // A [TextFieldState] on the view model: the state-based field is the one a keyboard can
    // insert into, and the format bar reads its selection.
    val composer = vm.composer

    val stops = vm.wallpaper.collectAsState().value?.stopsFor(isSystemInDarkTheme())
    // The long-press selects here too, on the conversation's rules.
    val selection by vm.selection.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val notice = rememberNotice(snackbar)
    val copy = rememberCopy(notice)
    BackHandler(enabled = selection.isNotEmpty()) { vm.clearSelection() }
    // The reaction bar over the one selected reply, as in the conversation.
    var listTop by remember { mutableIntStateOf(0) }
    var pickerFor by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(vm, listState) {
        vm.ownReply.collectLatest { id ->
            val index = vm.state.map { s -> s.rows.indexOfFirst { r -> r.members.any { it.localId == id } } }.first { it >= 0 }
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > index }
            listState.animateScrollToItem(index)
        }
    }
    CompositionLocalProvider(LocalNotice provides notice) {
        Box(Modifier.fillMaxSize()) {
            Scaffold(
                containerColor = stops?.first() ?: MaterialTheme.colorScheme.background,
                modifier = if (media.previewed() != null) Modifier.clearAndSetSemantics {} else Modifier,
            ) { padding ->
                val ground = stops?.let { Modifier.background(wallpaperBrush(it)) } ?: Modifier
                Column(Modifier.fillMaxSize().padding(padding).then(ground)) {
                    Box(Modifier.testTag(HeaderTags.HEADER)) {
                        if (selection.isNotEmpty()) {
                            ThreadSelectionBar(vm, state.bubbles.filter { it.localId in selection }, copy)
                        } else {
                            ThreadHeader(onBack)
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(
                            Modifier.fillMaxSize().onGloballyPositioned { listTop = it.positionInWindow().y.roundToInt() },
                            state = listState,
                            contentPadding = PaddingValues(vertical = 10.dp),
                        ) {
                            // The transcript's rows: a group names each run of replies.
                            items(state.rows, key = { it.key }, contentType = { it.bubble.type }) { row ->
                                ThreadRow(vm, row, selection, listTop, reactionBar = pickerFor == null, onMore = { pickerFor = it })
                            }
                        }
                        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
                    }
                    // The composer keeps its own ground for `ConversationControls`' reason: a
                    // background is drawn behind the messages and not behind the controls. A
                    // no-op today — `background` is what this Column already resolved to
                    // before wallpapers existed.
                    Surface(color = MaterialTheme.colorScheme.background) {
                        // The conversation screen's two gates, in the thread too: the notice
                        // stands where the composer stands, so nothing is typed or inserted
                        // that the server would refuse.
                        when (gate) {
                            // Under the preview the composer is not drawn: its caption is the
                            // one field.
                            ThreadGate.Open -> if (media.previewed() == null) ThreadComposer(vm, media, composer)

                            ThreadGate.AdminsOnly -> AnnouncementNotice()

                            ThreadGate.Blocked -> Text(
                                stringResource(Res.string.you_blocked_this_person),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
            media.previewed()?.let { draft ->
                MediaPreview(vm.composerMedia, draft, stringResource(Res.string.thread), canAdd = !vm.composerMedia.inRequest)
            }
        }
    }
    pickerFor?.let { localId ->
        ReactionPickerSheet(
            picker = vm.emojiPicker,
            onPick = { emoji ->
                vm.react(localId, emoji)
                vm.clearSelection()
                pickerFor = null
            },
            onDismiss = { pickerFor = null },
        )
    }
}

/**
 * One row of the thread, its wiring remembered per bubble as the conversation's is, so an
 * emission that leaves the row as it was skips it. No Reply and no nested thread: this
 * composer already replies to the root, and v1 shows direct replies only.
 */
@Composable
private fun ThreadRow(
    vm: ThreadViewModel,
    row: TranscriptRow,
    selection: Set<String>,
    listTop: Int,
    reactionBar: Boolean,
    onMore: (String) -> Unit,
) {
    val bubble = row.bubble
    val current = rememberUpdatedState(bubble)
    val id = bubble.localId
    val album = row.album != null
    val ids = remember(row.members) { row.members.map { it.localId } }
    val media = remember(vm, id, album) {
        val member = { b: Bubble -> threadMedia(vm, b.localId) }
        threadMedia(vm, id).let { if (album) it.copy(member = member) else it }
    }
    val actions = remember(vm, id) { BubbleActions(react = { emoji -> vm.react(id, emoji) }, delete = { vm.deleteMessage(id) }) }
    // An album selects and clears all its members together.
    val selected = ids.all { it in selection }
    val toggle = remember(vm, ids, album, selected) {
        when {
            !album -> ({ vm.toggleSelect(id) })
            selected -> ({ ids.forEach(vm::toggleSelect) })
            else -> ({ vm.selectAll(ids) })
        }
    }
    Column {
        RowDayChip(row)
        BubbleRow(
            row = row,
            onRetry = { vm.retry(id) },
            actions = actions,
            selection = RowSelection(selected = selected, active = selection.isNotEmpty(), toggle = toggle),
            anchored = {
                if (!album && reactionBar && selection == setOf(id)) {
                    ReactionBar(
                        mine = current.value.reactions.firstOrNull { it.mine }?.emoji,
                        topPx = listTop,
                        onPick = { emoji ->
                            vm.react(id, emoji)
                            vm.clearSelection()
                        },
                        onMore = { onMore(id) },
                    )
                }
            },
            media = media,
        )
    }
}

/** A thread bubble's media wiring, by the message's local [id]. */
private fun threadMedia(vm: ThreadViewModel, id: String) = BubbleMedia(
    onNeedThumbnail = { vm.ensureThumbnail(id) },
    onEnsureAnimated = { vm.ensureAnimated(id) },
    onLocalFileMissing = { vm.localFileMissing(id) },
    decode = vm::decodeImage,
    // The sticker resolver: a sticker ROOT reaches this surface through reply-on-anything, so
    // omitting this would be the defaulted-parameter hole the sibling test warns about.
    stickerPath = vm::stickerPath,
    stickerThumbPath = vm::stickerThumbPath,
)

/** The thread's header: Back and its title. */
@Composable
private fun ThreadHeader(onBack: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
        Row(
            // The selection bar's height, so no reply moves when one is selected.
            Modifier.fillMaxWidth().heightIn(min = HEADER_HEIGHT).padding(start = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.cd_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(stringResource(Res.string.thread), style = MaterialTheme.typography.titleMedium)
        }
    }
}

/**
 * The thread's contextual bar: what this screen can do to the [selected] replies, which is
 * Copy and, for my own, Delete. It offers no Reply, Forward, Star or Pin, as its menu did not.
 */
@Composable
private fun ThreadSelectionBar(vm: ThreadViewModel, selected: List<Bubble>, copy: (List<Bubble>) -> Unit) {
    val offer = selectionActions(selected, isGroup = false, canPin = false, pinnedIds = emptySet())
    var confirmDelete by remember { mutableStateOf(false) }
    val actions = buildList {
        if (offer.copy) {
            add(
                BarAction(Icons.Filled.ContentCopy, stringResource(Res.string.action_copy), {
                    copy(selected)
                    vm.clearSelection()
                }),
            )
        }
        if (offer.delete) add(BarAction(Icons.Filled.Delete, stringResource(Res.string.delete), { confirmDelete = true }))
    }
    SelectionBar(selected.size, vm::clearSelection, actions, overflow = emptyList())
    if (confirmDelete) {
        DeleteConfirmDialog(
            count = selected.size,
            unsent = false,
            onConfirm = {
                confirmDelete = false
                selected.forEach { vm.deleteMessage(it.localId) }
                vm.clearSelection()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/**
 * The thread's composer: its own preview — a keyboard GIF picked here is sent as a reply in
 * this thread, through the same controller rules the conversation's composer follows — the
 * format bar, and the field.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ThreadComposer(vm: ThreadViewModel, media: MediaCompose, composer: TextFieldState) {
    Column(Modifier.fillMaxWidth()) {
        MediaSheet(media, vm.composerMedia)
        FormatBar(composer)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            MessageField(
                state = composer,
                hint = stringResource(Res.string.composer_reply_hint),
                media = vm.composerMedia,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            val canSend = composer.text.isNotBlank()
            Box(
                Modifier.size(46.dp).clip(CircleShape)
                    .background(
                        if (canSend) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant,
                    )
                    .clickable { if (canSend) vm.send(composer.text.toString()) { composer.clearText() } },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(Res.string.cd_send_reply),
                    tint = if (canSend) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
