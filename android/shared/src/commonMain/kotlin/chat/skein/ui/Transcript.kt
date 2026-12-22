package chat.skein.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import chat.skein.resources.Res
import chat.skein.resources.cd_new_messages
import chat.skein.resources.cd_scroll_to_latest
import chat.skein.resources.unread_divider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock

/**
 * The conversation's scrolling transcript: the rows, where the list rests when the chat opens,
 * the ⌄ button and the floating date. Pulled out of `ConversationScreen` so each of those is a
 * compose test over plain rows, and so the screen stays under detekt's ceilings.
 *
 * - Where it opens. With unread messages taller than the viewport, the divider's top sits near
 *   the top, so the first unread message is the first thing read; when they fit, the list
 *   rests at the bottom with the divider in view. A jump ([jumpTarget]) replaces that target.
 * - Keeping your place. Whether the list has been placed is `rememberSaveable`, as the list
 *   state already is, so coming back from the viewer, the gallery or a thread does not re-run
 *   the opening scroll; the autoscroll moves the list only when the newest row really changed.
 *
 * @param ready the unread marker has been read, so the divider, if any, is in [rows].
 * @param jump an in-place jump: the target is scrolled to a third of the way down and flashed.
 * @param onJumpHandled the jump with this nonce was carried out (or given up), so its owner lets go
 *  of it: a request is used once, and a screen that comes back replays nothing.
 * @param paging how the window moves: older rows at the top, reading on at the bottom, ⌄.
 * @param row one row's bubble, given the width cap `min(0.80 × width, 520dp)` and, for the row a
 *  jump has marked, the flash's strength to read while drawing (null for every other row, so a
 */
@Suppress("LongParameterList") // One screen's list and the ⌄'s place over its notice.
@Composable
internal fun Transcript(
    rows: List<TranscriptRow>,
    listState: LazyListState,
    ready: Boolean,
    jumpTarget: Long?,
    jump: JumpRequest?,
    onJumpHandled: (Long) -> Unit,
    newestKey: String?,
    scrolledToBottom: Flow<Unit>,
    paging: TranscriptPaging,
    modifier: Modifier = Modifier,
    /** The height of the notice showing over the list's bottom, in pixels, 0 when none. */
    noticeHeight: () -> Int = { 0 },
    row: @Composable (TranscriptRow, Dp, (() -> Float)?) -> Unit,
) {
    val windowed = paging.windowed
    val windowedNow by rememberUpdatedState(windowed)
    val density = LocalDensity.current
    var positioned by rememberSaveable(jumpTarget) { mutableStateOf(false) }
    // The flash: which row, in state that changes twice per jump; its strength, animated apart
    // and read only while drawing.
    var flashSeq by remember { mutableStateOf<Long?>(null) }
    val flashAlpha = remember { Animatable(0f) }
    val flashStrength: () -> Float = remember(flashAlpha) { { flashAlpha.value } }
    val latestRows by rememberUpdatedState(rows)
    var lastNewest by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(rows.isNotEmpty(), ready, jumpTarget) {
        if (positioned || rows.isEmpty() || !ready) return@LaunchedEffect
        val target = jumpTarget
        listState.openAt(rows, target, with(density) { TOP_MARGIN.roundToPx() })
        positioned = true
        lastNewest = rows.firstOrNull()?.key
        if (target != null) flashRow(target, flashAlpha) { flashSeq = it }
    }

    // A jump in place: wait for the row (a jump outside the window moves the ceiling, and a
    // drained one arrives by sync), put it a third of the way down, and flash it for 1.2
    // seconds. The request is used once: its owner lets go of it as soon as it is carried out
    // or given up, so a screen that comes back (the viewer, a relaunch, the app lock's cover)
    // finds none. A counter kept here was lost under the lock and outlived its ViewModel across
    // process death. The flash runs on the screen's scope, past the request's end.
    LaunchedEffect(jump) {
        val request = jump ?: return@LaunchedEffect
        val index = withTimeoutOrNull(JUMP_WAIT_MS) {
            snapshotFlow { jumpIndex(latestRows, request.seq) }.first { it >= 0 }
        }
        if (index != null) {
            listState.scrollToItem(index)
            placeAt(listState, index) { viewport -> viewport / 3 }
            scope.launch { flashRow(request.seq, flashAlpha) { flashSeq = it } }
        }
        onJumpHandled(request.nonce)
    }

    // Auto-scroll only when the newest row really changed and the reader is already at the
    // bottom: never yank a reader out of history, and never on re-entry.
    LaunchedEffect(newestKey) {
        if (newestKey == null || !positioned) return@LaunchedEffect
        val arrived = !windowed && lastNewest != null && newestKey != lastNewest
        if (arrived && listState.firstVisibleItemIndex < AUTOSCROLL_ROWS) {
            listState.animateScrollToItem(0)
        }
        lastNewest = newestKey
    }

    // The reader's own send while scrolled up takes the list down, to the send itself: the
    // send released the window, and the list waits for those rows.
    val toNewest: suspend () -> Unit = {
        withTimeoutOrNull(JUMP_WAIT_MS) { snapshotFlow { windowedNow }.first { !it } }
        if (listState.firstVisibleItemIndex > FAR_ROWS) listState.scrollToItem(SNAP_ROW)
        listState.animateScrollToItem(0)
    }
    LaunchedEffect(Unit) { scrolledToBottom.collect { toNewest() } }

    // Reaching the newest row of a windowed transcript reads on.
    LaunchedEffect(positioned, listState.firstVisibleItemIndex) {
        if (positioned && listState.firstVisibleItemIndex == 0) paging.onBottom()
    }

    // Decided here, in the screen's composition, before the effect below records the newest
    // key: the rows themselves compose later, in the list's measure.
    val arrivedKey = arrivedKey(newestKey, lastNewest, positioned && !windowed)

    BoxWithConstraints(modifier) {
        val maxBubbleWidth = min(maxWidth * BUBBLE_WIDTH_FRACTION, MAX_BUBBLE_WIDTH)
        LazyColumn(
            state = listState,
            // Index 0 is the newest; pending rows collapse to MAX_INT under COALESCE and
            // therefore occupy indices 0..n, which reverseLayout renders at the visual bottom.
            reverseLayout = true,
            contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            // key = the row's key: a bubble's local_id, which does not change when a pending
            // message is acked, or an album's oldest member's.
            items(rows, key = { it.key }, contentType = { if (it.album != null) "album" else it.bubble.type }) { item ->
                // One root composable per item: under reverseLayout a lazy item's several root
                // placeables stack bottom-up, which put the chip under its bubble.
                Column(
                    Modifier
                        .animateItem(
                            fadeInSpec = tween(ROW_FADE_MS),
                            placementSpec = spring(
                                stiffness = Spring.StiffnessMediumLow,
                                visibilityThreshold = IntOffset.VisibilityThreshold,
                            ),
                        )
                        // A row that arrives while the chat is open is the newest, and the
                        // list reaches it by scrolling, which `animateItem` does not fade.
                        .then(rememberArrivalFade(item.key, item.key == arrivedKey)),
                ) { TranscriptItem(item, maxBubbleWidth, flashSeq, flashStrength, row) }
            }
            item { LaunchedEffect(rows.size) { paging.onLoadOlder() } }
        }

        FloatingDay(listState, rows, Modifier.align(Alignment.TopCenter))

        ScrollToLatest(
            listState = listState,
            rows = rows,
            positioned = positioned,
            noticeHeight = noticeHeight,
            onTap = {
                paging.onLatest()
                scope.launch { toNewest() }
            },
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 12.dp),
        )
    }
}

/**
 * How the transcript's window moves: [onLoadOlder] at the top, [onBottom] when the newest row
 * of the window is on screen (a [windowed] transcript, one that stops short of the newest
 * message, reads on; its newest row then changes because the window grew, which the autoscroll
 * must not follow), and [onLatest] for the ⌄ button.
 */
@Immutable
internal data class TranscriptPaging(
    val onLoadOlder: () -> Unit,
    val onBottom: () -> Unit = {},
    val windowed: Boolean = false,
    val onLatest: () -> Unit = onBottom,
)

/**
 * Where the list rests when the chat opens: at a jump's target, else the first unread near the
 * top.
 */
private suspend fun LazyListState.openAt(rows: List<TranscriptRow>, target: Long?, topMarginPx: Int) {
    if (target != null) {
        val index = rows.indexOfLast { r -> r.members.any { it.seq != null && it.seq >= target } }
        scrollToItem(index.coerceAtLeast(0))
        return
    }
    scrollToItem(0)
    val divider = rows.indexOfFirst { it.unreadDivider != null }
    if (divider > 0) placeNearTop(this, divider, topMarginPx)
}

/**
 * One item's day chip, unread divider and row, the row given the flash only when a jump marked
 * it.
 */
@Composable
private fun TranscriptItem(
    item: TranscriptRow,
    maxBubbleWidth: Dp,
    flashSeq: Long?,
    flashStrength: () -> Float,
    row: @Composable (TranscriptRow, Dp, (() -> Float)?) -> Unit,
) {
    RowDayChip(item)
    item.unreadDivider?.let { UnreadDivider(it) }
    val flashed = flashSeq != null && item.members.any { it.seq == flashSeq }
    row(item, maxBubbleWidth, if (flashed) flashStrength else null)
}

@Composable
internal fun RowDayChip(row: TranscriptRow) {
    val dayNow = remember { Clock.System.now().toEpochMilliseconds() }
    row.dayBreak?.let { DaySeparator(dayLabelText(it, dayNow)) }
}

@Composable
private fun rememberArrivalFade(key: String, arrival: Boolean): Modifier {
    val still = rememberMotionStill()
    val fade = remember(key) { Animatable(arrivalStartAlpha(arrival, still)) }
    LaunchedEffect(key) { if (fade.value < 1f) fade.animateTo(1f, tween(ROW_FADE_MS)) }
    return if (fade.value < 1f) Modifier.graphicsLayer { alpha = fade.value } else Modifier
}

/**
 * The newest row's key when it arrived while the chat was open (positioned, and not the last
 * seen).
 */
private fun arrivedKey(newest: String?, lastSeen: String?, positioned: Boolean): String? =
    newest.takeIf { positioned && lastSeen != null && it != lastSeen }

/**
 * Where an arriving row's fade starts: clear, unless motion is off, when it is whole at once.
 */
internal fun arrivalStartAlpha(arrival: Boolean, still: Boolean): Float = if (arrival && !still) 0f else 1f

/**
 * Whether the system's "remove animations" is on, read in the composition itself from its own
 * motion scale: [rememberReduceMotion] learns it one frame later, too late for a first frame.
 */
@Composable
internal fun rememberMotionStill(): Boolean = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

/** The row a jump to [seq] lands on, or -1 while the window cannot place it. */
internal fun jumpIndex(rows: List<TranscriptRow>, seq: Long): Int {
    val exact = rows.indexOfFirst { r -> r.members.any { it.seq == seq } }
    if (exact >= 0) return exact
    val brackets = rows.any { r -> r.members.any { it.seq != null && it.seq <= seq } }
    return if (brackets) rows.indexOfLast { r -> r.members.any { it.seq != null && it.seq >= seq } } else -1
}

/** Marks row [seq] and fades [alpha] from 1 to 0 over 1.2 seconds, then unmarks it. */
private suspend fun flashRow(seq: Long, alpha: Animatable<Float, *>, mark: (Long?) -> Unit) {
    alpha.snapTo(1f)
    mark(seq)
    alpha.animateTo(0f, tween(FLASH_MS))
    mark(null)
}

private suspend fun placeAt(listState: LazyListState, index: Int, fromTop: (Int) -> Int) {
    val placed = listState.layoutInfo
    val item = placed.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val viewport = placed.viewportEndOffset - placed.viewportStartOffset
    val rise = viewport - item.offset - item.size - fromTop(viewport)
    if (rise > 0) listState.scrollBy(-rise.toFloat())
}

/**
 * Moves the divider row's top to [margin] below the viewport's top, unless it already shows
 * with the list at the bottom (the unread run fits).
 */
private suspend fun placeNearTop(listState: LazyListState, index: Int, margin: Int) {
    val info = listState.layoutInfo
    val shown = info.visibleItemsInfo.firstOrNull { it.index == index }
    if (shown != null && shown.offset + shown.size <= info.viewportEndOffset) return
    listState.scrollToItem(index)
    placeAt(listState, index) { margin }
}

private data class OpeningUnread(val mark: Long, val count: Int)

private fun openingUnread(rows: List<TranscriptRow>): OpeningUnread? {
    val divider = rows.firstOrNull { it.unreadDivider != null } ?: return null
    val first = divider.members.mapNotNull { it.seq }.minOrNull() ?: return null
    return OpeningUnread(mark = first - 1, count = requireNotNull(divider.unreadDivider).toInt())
}

internal fun newSince(rows: List<TranscriptRow>, leftBottomSeq: Long?): Int {
    val mark = leftBottomSeq ?: return 0
    return rows.sumOf { row -> row.members.count { !it.mine && !it.system && (it.seq ?: 0L) > mark } }
}

private fun unreadBelow(rows: List<TranscriptRow>, opening: OpeningUnread, lowestVisible: Int): Int {
    val unread = { row: TranscriptRow -> row.members.count { !it.mine && !it.system && (it.seq ?: 0L) > opening.mark } }
    val loadedAll = rows.sumOf { row -> row.members.count { (it.seq ?: 0L) > opening.mark } }
    val below = rows.take(lowestVisible.coerceIn(0, rows.size)).sumOf(unread)
    return below + (opening.count - loadedAll).coerceAtLeast(0)
}

/**
 * The date the floating chip shows: the day of the topmost visible row — the largest visible
 * index, since the list is reversed — or null when that row's own inline chip is already at
 * the top, so one date never shows twice.
 */
internal fun floatingDayFor(visibleRowIndices: List<Int>, rows: List<TranscriptRow>, topmostChipAtTop: Boolean): Long? {
    val topmost = visibleRowIndices.filter { it in rows.indices }.maxOrNull() ?: return null
    val row = rows[topmost]
    if (topmostChipAtTop && row.dayBreak != null) return null
    return row.members.first().createdAt
}

@Composable
private fun UnreadDivider(count: Long) {
    val colors = LocalBubbleColors.current
    Text(
        pluralStringResource(Res.plurals.unread_divider, count.toInt(), count.toInt()),
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
        color = colors.onChip,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .padding(top = 12.dp, bottom = 4.dp)
            .fillMaxWidth()
            .background(colors.chipFill)
            .padding(vertical = 6.dp)
            .testTag(TranscriptTags.UNREAD_DIVIDER),
    )
}

/** The round ⌄ button and its derived count. */
@Composable
private fun ScrollToLatest(
    listState: LazyListState,
    rows: List<TranscriptRow>,
    positioned: Boolean,
    noticeHeight: () -> Int,
    onTap: () -> Unit,
    modifier: Modifier,
) {
    val density = LocalDensity.current
    val threshold = with(density) { LATEST_THRESHOLD.roundToPx() }
    val notice = noticeHeight()
    val lift by animateDpAsState(if (notice > 0) with(density) { notice.toDp() } + NOTICE_GAP else 0.dp, label = "latestLift")
    val away by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > threshold }
    }
    var leftBottomSeq by rememberSaveable { mutableStateOf<Long?>(null) }
    var openingDecided by rememberSaveable { mutableStateOf(false) }
    val opening = remember(rows) { openingUnread(rows) }
    LaunchedEffect(away, positioned) {
        if (!positioned) return@LaunchedEffect
        val first = !openingDecided
        openingDecided = true
        leftBottomSeq = when {
            first && away && opening != null -> opening.mark
            away -> leftBottomSeq ?: rows.maxOfOrNull { r -> r.members.maxOf { it.seq ?: 0L } }
            else -> null
        }
    }
    val count by remember(rows, leftBottomSeq, opening) {
        derivedStateOf {
            if (opening != null && opening.mark == leftBottomSeq) {
                val lowestVisible = listState.layoutInfo.visibleItemsInfo.minOfOrNull { it.index } ?: 0
                unreadBelow(rows, opening, lowestVisible)
            } else {
                newSince(rows, leftBottomSeq)
            }
        }
    }
    val description = if (count > 0) {
        pluralStringResource(Res.plurals.cd_new_messages, count, count)
    } else {
        stringResource(Res.string.cd_scroll_to_latest)
    }
    AnimatedVisibility(
        away,
        modifier.offset { IntOffset(0, -lift.roundToPx()) },
        enter = scaleIn() + fadeIn(),
        exit = scaleOut() + fadeOut(),
    ) {
        Box {
            SmallFloatingActionButton(
                onClick = onTap,
                // Round: the small FAB's default is the theme's 14dp corners.
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(LATEST_SIZE).testTag(TranscriptTags.LATEST_BUTTON).semantics { contentDescription = description },
            ) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
            }
            if (count > 0) {
                Badge(Modifier.align(Alignment.TopEnd), containerColor = MaterialTheme.colorScheme.secondary) {
                    Text("$count", modifier = Modifier.testTag(TranscriptTags.LATEST_BADGE))
                }
            }
        }
    }
}

/** The date floating at the top while the transcript scrolls, and for 1.5 seconds after. */
@Composable
private fun FloatingDay(listState: LazyListState, rows: List<TranscriptRow>, modifier: Modifier) {
    val chipZone = with(LocalDensity.current) { CHIP_AT_TOP.roundToPx() }
    val day by remember(rows) {
        derivedStateOf {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo.map { it.index }
            val topmost = info.visibleItemsInfo.filter { it.index in rows.indices }.maxByOrNull { it.index }
            val fromTop = topmost?.let { info.viewportEndOffset - (it.offset + it.size) } ?: Int.MAX_VALUE
            floatingDayFor(visible, rows, topmostChipAtTop = fromTop in -chipZone..chipZone)
        }
    }
    var showing by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            showing = true
        } else {
            delay(FLOATING_LINGER_MS)
            showing = false
        }
    }
    val now = remember { Clock.System.now().toEpochMilliseconds() }
    AnimatedVisibility(showing && day != null, modifier.padding(top = 8.dp), enter = fadeIn(), exit = fadeOut()) {
        day?.let { DayChip(dayLabelText(it, now), Modifier.testTag(TranscriptTags.FLOATING_DAY)) }
    }
}

private const val BUBBLE_WIDTH_FRACTION = 0.8f

private const val AUTOSCROLL_ROWS = 3

/**
 * A ⌄ tap more than this many rows away snaps to [SNAP_ROW] first, so it never animates
 * through a thousand.
 */
private const val FAR_ROWS = 30
private const val SNAP_ROW = 10
private const val FLOATING_LINGER_MS = 1_500L
private const val FLASH_MS = 1_200
private const val JUMP_WAIT_MS = 5_000L
private val TOP_MARGIN = 8.dp
private val LATEST_THRESHOLD = 200.dp
private val LATEST_SIZE = 40.dp

/** The space between a notice's top and the ⌄ it lifts. */
private val NOTICE_GAP = 8.dp
private val CHIP_AT_TOP = 40.dp

private const val ROW_FADE_MS = 180
