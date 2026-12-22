package chat.skein.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import chat.skein.db.RecentGifs
import chat.skein.resources.Res
import chat.skein.resources.action_send
import chat.skein.resources.cd_backspace
import chat.skein.resources.cd_recent_gif
import chat.skein.resources.cd_sticker_credits
import chat.skein.resources.gif_recent_empty
import chat.skein.resources.gif_search_keyboard
import chat.skein.resources.panel_recent
import chat.skein.resources.panel_tab_emoji
import chat.skein.resources.panel_tab_gifs
import chat.skein.resources.panel_tab_stickers
import chat.skein.resources.sticker_empty
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal object PanelTags {
    const val PANEL = "composerPanel"
    const val GRID = "stickerGrid"
    const val CREDIT = "stickerCredit"
}

/**
 * What stands under the composer: nothing, the keyboard, or the emoji, sticker and GIF panel
 * in the keyboard's place. `Keyboard` is the moment between a tap on the field and the
 * keyboard's arrival, when the panel's height is held so the composer does not jump.
 */
internal enum class Panel { None, Keyboard, Emoji }

private enum class PanelTab { Emoji, Stickers, Gifs }

/**
 * The panel's state, held by the composer: which of [Panel] shows, the panel's height, and the
 * keyboard's height on this frame, which [PanelSlot] takes off the panel's.
 */
@Stable
internal class PanelState(private val keyboard: SoftwareKeyboardController?) {
    var shown by mutableStateOf(Panel.None)
        internal set

    // Snapshot state, as rememberUpdatedState's value is: [PanelSlot] reads them in its own
    // scope, which a plain field would let it skip while the keyboard moves.
    var height by mutableStateOf(DEFAULT_PANEL_HEIGHT)
        internal set
    var ime by mutableStateOf(0.dp)
        internal set

    /**
     * Counts the asks for the keyboard; [rememberPanelState] answers each on a later frame.
     */
    var keyboardAsks by mutableStateOf(0)
        private set

    /** ☺: the keyboard goes and the panel takes its place. */
    fun open() {
        keyboard?.hide()
        shown = Panel.Emoji
    }

    fun close() {
        shown = Panel.None
    }

    /** ⌨, or "Search GIFs with your keyboard": the keyboard comes back into the field. */
    fun openKeyboard() {
        shown = Panel.Keyboard
        keyboardAsks++
    }

    /** Whether the message field this panel serves has the focus. */
    var fieldFocused by mutableStateOf(false)
        private set

    /**
     * On the message field: its focus, which makes the keyboard its own, and a touch on it
     * while the panel shows, which brings the keyboard back to replace the panel.
     */
    val field: Modifier = Modifier
        .onFocusChanged { fieldFocused = it.isFocused }
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (shown == Panel.Emoji) shown = Panel.Keyboard
            }
        }
}

/**
 * The composer's [PanelState]. [keyboard] reads the keyboard's height over the navigation bar
 * in pixels, and is only ever called outside composition: a height passed in as a value made
 * its caller read the inset in composition, so the whole composer, and the preview's,
 * recomposed on every frame of every keyboard animation.
 */
@Composable
internal fun rememberPanelState(focus: FocusRequester, keyboard: Density.() -> Int = keyboardAboveNavigation()): PanelState {
    val controller = LocalSoftwareKeyboardController.current
    val state = remember(controller) { PanelState(controller) }
    val density = LocalDensity.current
    val reader by rememberUpdatedState(keyboard)
    val window = LocalWindowInfo.current
    val size = window.containerSize
    val landscape = size.width > size.height
    val fallback = with(LocalDensity.current) {
        if (size.height > 0) minOf(DEFAULT_PANEL_HEIGHT, (size.height * FALLBACK_SHARE).toDp()) else DEFAULT_PANEL_HEIGHT
    }
    state.height = KeyboardHeight.of(landscape) ?: fallback
    LaunchedEffect(state, landscape, density, window) {
        snapshotFlow { Triple(reader(density).coerceAtLeast(0), state.shown, window.isWindowFocused && state.fieldFocused) }
            .collectLatest { (px, _, ours) ->
                val ime = with(density) { px.toDp() }
                state.ime = ime
                if (px <= 0) return@collectLatest
                delay(KEYBOARD_SETTLE_MS)
                if (ours) KeyboardHeight.keep(landscape, ime)
                if (state.shown == Panel.Keyboard) state.shown = Panel.None
            }
    }
    // The keyboard replaces the panel: once it rises, the panel goes. On the edge only, not
    // while it stays: ☺ over a keyboard shows the panel while that keyboard is still sliding
    // out.
    LaunchedEffect(state, density) {
        snapshotFlow { reader(density) > 0 }.collect { visible -> if (visible && state.shown == Panel.Emoji) state.shown = Panel.None }
    }
    LaunchedEffect(state.keyboardAsks) { if (state.keyboardAsks > 0) focusWithKeyboard(focus, controller, window) }
    // A keyboard that never comes (a hardware keyboard, a refused request) leaves no
    // placeholder. The wait is generous: on one emulator the keyboard began to rise 0.9 s
    // after ⌨, and a placeholder that gave up at 0.6 s dropped the composer to the bottom of
    // the screen.
    LaunchedEffect(state.shown) {
        if (state.shown != Panel.Keyboard) return@LaunchedEffect
        delay(KEYBOARD_WAIT_MS)
        if (state.shown == Panel.Keyboard && state.ime <= 0.dp) state.shown = Panel.None
    }
    return state
}

/**
 * The panel's place under a composer, shared by the conversation and the preview's caption. The
 * root pads for the keyboard as it animates, so the slot is only what the keyboard does not
 * already cover: the panel's height less the keyboard's inset on this frame. The composer then
 * rests at the panel's height on every frame of a swap, both ways: as the keyboard slides out
 * under ☺ the slot grows with it, and as it rises under ⌨ the slot shrinks.
 */
@Composable
internal fun PanelSlot(panel: PanelState, keyboard: (Density.() -> Int)? = null, content: @Composable () -> Unit) {
    if (panel.shown == Panel.None) return
    val ime = WindowInsets.ime
    val nav = WindowInsets.navigationBars
    val keyboardNow = keyboard ?: { (ime.getBottom(this) - nav.getBottom(this)).coerceAtLeast(0) }
    Box(
        Modifier.fillMaxWidth().layout { measurable, constraints ->
            val full = panel.height.roundToPx()
            val slot = (full - keyboardNow()).coerceIn(0, full)
            val placeable = measurable.measure(constraints.copy(minHeight = full, maxHeight = full))
            // Top-aligned at full height: what the keyboard still covers is drawn behind it.
            layout(constraints.constrainWidth(placeable.width), constraints.constrainHeight(slot)) { placeable.place(0, 0) }
        },
    ) {
        content()
    }
}

/**
 * Focuses [focus]'s field and brings the keyboard. The keyboard is asked for a frame after the
 * focus: the field's input session starts once its focus lands, and Android drops a request
 * made before that, which left a focused field with no keyboard.
 */
internal suspend fun focusWithKeyboard(focus: FocusRequester, keyboard: SoftwareKeyboardController?, window: WindowInfo) {
    runCatching { focus.requestFocus() }
    snapshotFlow { window.isWindowFocused }.first { it }
    withFrameNanos { }
    keyboard?.show()
}

/**
 * A reader of the keyboard's height over the navigation bar, in pixels, which the panel stands
 * in for: [PanelSlot]'s own, called in a snapshot flow, never in composition.
 */
@Composable
private fun keyboardAboveNavigation(): Density.() -> Int {
    val ime = WindowInsets.ime
    val nav = WindowInsets.navigationBars
    return remember(ime, nav) { { (ime.getBottom(this) - nav.getBottom(this)).coerceAtLeast(0) } }
}

/**
 * The keyboard's latest settled height in this process, in each orientation. It is app-wide,
 * as messengers keep it, so a chat opened after the keyboard showed elsewhere opens its panel
 * at the keyboard's height too. A rotation keeps the process, and the other orientation's
 * keyboard is another height.
 */
internal object KeyboardHeight {
    private var portrait by mutableStateOf<Dp?>(null)
    private var landscape by mutableStateOf<Dp?>(null)

    /** The height kept in this orientation, or null when none has settled in it yet. */
    fun of(landscape: Boolean): Dp? = if (landscape) this.landscape else portrait

    fun keep(landscape: Boolean, height: Dp) {
        if (landscape) this.landscape = height else portrait = height
    }

    /** For tests: nothing seen. */
    fun forget() {
        portrait = null
        landscape = null
    }
}

/**
 * With no keyboard seen in this orientation, the panel takes at most this share of the window.
 */
private const val FALLBACK_SHARE = 0.45f

/** The panel's height before any keyboard has been seen. */
internal val DEFAULT_PANEL_HEIGHT = 280.dp

/** [emoji] in at the caret, replacing a selection, with the caret after it. */
internal fun insertAtCaret(field: TextFieldState, emoji: String) {
    field.edit {
        val at = selection.min
        replace(selection.min, selection.max, emoji)
        selection = TextRange(at + emoji.length)
    }
}

/**
 * The panel's ⌫: the whole emoji cluster before the caret (a family's seven code points in one
 * press, a flag, a skin tone with its emoji), else one code point, a surrogate pair kept
 * together, which is what the keyboard's own ⌫ does. A selection is deleted as it stands.
 */
internal fun backspaceCluster(field: TextFieldState) {
    field.edit {
        if (!selection.collapsed) {
            val at = selection.min
            replace(selection.min, selection.max, "")
            selection = TextRange(at)
            return@edit
        }
        val caret = selection.min
        if (caret == 0) return@edit
        val start = lastClusterStart(toString().substring(0, caret))
        replace(start, caret, "")
        selection = TextRange(start)
    }
}

@Composable
internal fun ComposerPanel(
    vm: ConversationViewModel,
    field: TextFieldState,
    height: Dp,
    onSearchGifs: () -> Unit,
    onOpenAcknowledgements: (() -> Unit)?,
    media: Boolean = true,
) {
    var chosen by rememberSaveable { mutableStateOf(PanelTab.Emoji) }
    val tab = if (media) chosen else PanelTab.Emoji
    Column(Modifier.fillMaxWidth().height(height).testTag(PanelTags.PANEL)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                PanelTab.Emoji -> vm.emojiPicker.Picker(onEmoji = { insertAtCaret(field, it) }, modifier = Modifier.fillMaxSize())
                PanelTab.Stickers -> StickerTab(vm, onOpenAcknowledgements)
                PanelTab.Gifs -> GifTab(vm, onSearchGifs)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            PanelTabChip(Res.string.panel_tab_emoji, tab == PanelTab.Emoji) { chosen = PanelTab.Emoji }
            if (media) {
                PanelTabChip(Res.string.panel_tab_stickers, tab == PanelTab.Stickers) { chosen = PanelTab.Stickers }
                PanelTabChip(Res.string.panel_tab_gifs, tab == PanelTab.Gifs) { chosen = PanelTab.Gifs }
            }
            Box(Modifier.weight(1f))
            IconButton({ backspaceCluster(field) }) {
                Icon(
                    Icons.AutoMirrored.Filled.Backspace,
                    stringResource(Res.string.cd_backspace),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PanelTabChip(label: StringResource, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(stringResource(label)) }, modifier = Modifier.padding(end = 6.dp))
}

/** One sticker in a grid: its id, and its emoji for the spoken label. */
data class StickerCellItem(val id: String, val emoji: String?)

/**
 * The Stickers tab: "Recent" first (my last distinct stickers), then each pack by its first
 * sticker at 32dp, over the grid of the one chosen.
 */
@Composable
private fun StickerTab(vm: ConversationViewModel, onOpenAcknowledgements: (() -> Unit)?) {
    LaunchedEffect(Unit) { vm.refreshStickers() }
    val packs by vm.stickerPacks.collectAsState()
    val recent by vm.recentStickers.collectAsState()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val showing = selected ?: if (recent.isNotEmpty()) RECENT else packs.firstOrNull()?.id
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (recent.isNotEmpty()) {
                FilterChip(showing == RECENT, { selected = RECENT }, label = { Text(stringResource(Res.string.panel_recent)) })
            }
            packs.forEach { pack ->
                val cover by vm.stickersIn(pack.id).collectAsState(emptyList())
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (showing == pack.id) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .selectable(selected = showing == pack.id, role = Role.Tab, onClick = { selected = pack.id })
                        .semantics { contentDescription = pack.title },
                    contentAlignment = Alignment.Center,
                ) {
                    cover.firstOrNull()?.let { StickerThumb(it.id, vm::stickerThumbPath, vm::decodeImage, Modifier.size(32.dp)) }
                }
            }
        }
        when {
            showing == RECENT -> StickerGrid(
                recent.map { StickerCellItem(it.sticker_id, it.emoji) },
                attribution = null,
                onPick = vm::sendSticker,
                onOpenAcknowledgements = null,
                resolveThumb = vm::stickerThumbPath,
                decode = vm::decodeImage,
            )

            // Keyed by the pack, so another pack opens at its start, not at the last one's
            // scroll.
            showing != null -> key(showing) {
                val stickers by vm.stickersIn(showing).collectAsState(emptyList())
                StickerGrid(
                    stickers.map { StickerCellItem(it.id, it.emoji) },
                    attribution = packs.find { it.id == showing }?.attribution,
                    onPick = vm::sendSticker,
                    onOpenAcknowledgements = onOpenAcknowledgements,
                    resolveThumb = vm::stickerThumbPath,
                    decode = vm::decodeImage,
                )
            }

            else -> Text(
                stringResource(Res.string.sticker_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

@Composable
internal fun StickerGrid(
    stickers: List<StickerCellItem>,
    attribution: String?,
    onPick: (String) -> Unit,
    onOpenAcknowledgements: (() -> Unit)?,
    resolveThumb: suspend (String) -> String? = { null },
    decode: suspend (String, Int) -> ImageBitmap? = { _, _ -> null },
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(STICKER_COLUMNS),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize().testTag(PanelTags.GRID),
    ) {
        items(stickers, key = { it.id }) { sticker ->
            val label = sticker.emoji?.let { "Sticker: $it" }
            Box(
                Modifier
                    .aspectRatio(1f)
                    .clickable(onClickLabel = label) { onPick(sticker.id) }
                    .semantics { if (label != null) contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                StickerThumb(sticker.id, resolveThumb, decode, Modifier.fillMaxSize().padding(4.dp))
            }
        }
        // Not before the stickers: the grid keeps its first visible item in view as items load
        // ahead of it, so a credit alone on the first frame opened the pack at its end.
        if (!attribution.isNullOrBlank() && stickers.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "credit") {
                val creditLabel = stringResource(Res.string.cd_sticker_credits)
                Text(
                    attribution,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .testTag(PanelTags.CREDIT)
                        .then(
                            if (onOpenAcknowledgements !=
                                null
                            ) {
                                Modifier.clickable(onClickLabel = creditLabel, onClick = onOpenAcknowledgements)
                            } else {
                                Modifier
                            },
                        )
                        .padding(vertical = 8.dp),
                )
            }
        }
    }
}

/** A sticker's still thumbnail, fetched once and decoded at the grid's edge. */
@Composable
private fun StickerThumb(
    id: String,
    resolveThumb: suspend (String) -> String?,
    decode: suspend (String, Int) -> ImageBitmap?,
    modifier: Modifier,
) {
    var image by remember(id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(id) { image = resolveThumb(id)?.let { decode(it, STICKER_EDGE_PX) } }
    image?.let { Image(it, contentDescription = null, modifier = modifier) }
}

/**
 * The GIFs tab: recent GIFs, sent and received, three across and looping under the
 * reduce-motion rule; a tap sends one with the reply target and no caption. Search is the
 * keyboard's, one tap away, and the tab says so.
 */
@Composable
private fun GifTab(vm: ConversationViewModel, onSearchGifs: () -> Unit) {
    val gifs by vm.recentGifs.collectAsState()
    Column(Modifier.fillMaxSize()) {
        if (gifs.isEmpty()) {
            Text(
                stringResource(Res.string.gif_recent_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp).weight(1f),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(GIF_COLUMNS),
                contentPadding = PaddingValues(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f),
            ) {
                itemsIndexed(gifs, key = { _, gif -> gif.local_id }) { i, gif -> GifCell(vm, gif, i + 1, gifs.size) }
            }
        }
        TextButton(onSearchGifs, Modifier.padding(horizontal = 8.dp)) { Text(stringResource(Res.string.gif_search_keyboard)) }
    }
}

@Composable
private fun GifCell(vm: ConversationViewModel, gif: RecentGifs, position: Int, count: Int) {
    val reduceMotion = rememberReduceMotion()
    val path = gif.local_path
    val ratio = if ((gif.width ?: 0) > 0 && (gif.height ?: 0) > 0) (gif.width ?: 1).toFloat() / (gif.height ?: 1).toFloat() else 1f
    // Named like the sticker cells beside it: "GIF, 2 of 5", and double-tap sends.
    val label = stringResource(Res.string.cd_recent_gif, position, count)
    val send = stringResource(Res.string.action_send)
    Box(
        Modifier
            .aspectRatio(ratio.coerceIn(0.5f, 2f))
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClickLabel = send) { vm.sendGif(gif.local_id) }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (path != null && !reduceMotion) {
            AsyncImage(
                model = path.toPath(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            var still by remember(gif.local_id) { mutableStateOf<ImageBitmap?>(null) }
            LaunchedEffect(gif.local_id, gif.thumb_path) {
                val thumb = gif.thumb_path
                if (thumb == null) vm.ensureThumbnail(gif.local_id) else still = vm.decodeImage(thumb, STICKER_EDGE_PX)
            }
            still?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
    }
}

private const val RECENT = "recent"

/**
 * How long the panel's height is held for a keyboard that may never come (a hardware one).
 */
private const val KEYBOARD_WAIT_MS = 2_000L

/** How long the keyboard's inset holds still before its height counts as settled. */
private const val KEYBOARD_SETTLE_MS = 200L
private const val STICKER_COLUMNS = 4
private const val GIF_COLUMNS = 3
