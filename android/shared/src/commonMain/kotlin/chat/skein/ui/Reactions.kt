package chat.skein.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import chat.skein.resources.Res
import chat.skein.resources.cd_more_reactions
import chat.skein.resources.cd_reactions
import chat.skein.resources.cd_remove_reaction
import chat.skein.resources.quote_you
import chat.skein.resources.reactions_all
import chat.skein.resources.reactions_tap_to_remove
import chat.skein.resources.reactions_title
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

internal object ReactionTags {
    const val BAR = "reactionBar"
    const val PILL = "reactionPill"
}

internal val QUICK_SET = listOf("👍", HEART, "😂", "😮", "😢", "🙏")

/**
 * One person's reaction, for the reactions sheet. [name] is null until the profile is held.
 */
data class Reactor(val userId: String, val name: String?, val avatarUrl: String?, val emoji: String, val mine: Boolean)

/**
 * The reactions sheet's content for [localId]: its [reactors], mine first, and the ids to
 * fetch.
 */
data class ReactionsSheet(val localId: String, val reactors: List<Reactor>, val unresolvedUserIds: List<String>)

/**
 * Where a screen's reaction bar may sit: never above [topPx], the top of its list in the
 * window.
 */
data class ReactionBarHost(val topPx: Int = 0, val onMore: (String) -> Unit = {})

/**
 * The floating reaction bar: the six quick reactions, [mine] ringed, and "+" for any emoji, in
 * a [Popup] anchored to the one selected bubble.
 */
@Composable
internal fun ReactionBar(mine: String?, topPx: Int, onPick: (String?) -> Unit, onMore: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val gap = with(LocalDensity.current) { BAR_GAP.roundToPx() }
    val position = remember(gap, topPx) { AboveOrBelow(gap, topPx) }
    Popup(popupPositionProvider = position) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            shadowElevation = 6.dp,
            tonalElevation = 2.dp,
            modifier = Modifier.testTag(ReactionTags.BAR),
        ) {
            val removeLabel = stringResource(Res.string.cd_remove_reaction)
            Row(Modifier.padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                QUICK_SET.forEach { emoji ->
                    val ringed = emoji == mine
                    Box(
                        Modifier
                            .size(BAR_CELL)
                            .clip(CircleShape)
                            .then(if (ringed) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
                            .clickable(onClickLabel = if (ringed) removeLabel else null) {
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                onPick(if (ringed) null else emoji)
                            }
                            .semantics { selected = ringed },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(emoji, fontSize = 32.sp, lineHeight = 36.sp)
                    }
                }
                IconButton(onMore) { Icon(Icons.Filled.Add, stringResource(Res.string.cd_more_reactions)) }
            }
        }
    }
}

/**
 * Above the anchor when the list has room for the bar there, else below it; centred on it, and
 * kept inside the window.
 */
private class AboveOrBelow(private val gap: Int, private val topPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val above = anchorBounds.top - gap - popupContentSize.height
        val y = if (above >= topPx) above else anchorBounds.bottom + gap
        val centred = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        val x = centred.coerceIn(gap, maxOf(gap, windowSize.width - popupContentSize.width - gap))
        return IntOffset(x, y)
    }
}

/** "+": the platform emoji picker in a sheet, for a reaction outside the quick six. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReactionPickerSheet(picker: EmojiPickerUi, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    ModalBottomSheet(onDismissRequest = onDismiss) {
        picker.Picker(
            onEmoji = { emoji ->
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                onPick(emoji)
            },
            modifier = Modifier.fillMaxWidth().height(PICKER_HEIGHT),
        )
    }
}

/**
 * The reaction pill: one per bubble, up to three distinct emoji, most used first, then the
 * total when more than one person reacted. Drawn in `reactionPill` with a 2dp border in the
 * page colour, so it reads as cut out of the bubble it overlaps. A tap opens who reacted.
 */
@Composable
internal fun ReactionPill(reactions: List<ReactionChip>, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    val colors = LocalBubbleColors.current
    val total = reactions.sumOf { it.count }.toInt()
    val said = pluralStringResource(Res.plurals.cd_reactions, total, total, reactions.joinToString(", ") { "${it.emoji} ${it.count}" })
    // Fully round at any height.
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier
            .testTag(ReactionTags.PILL)
            .height(pillHeight())
            .clip(shape)
            .background(colors.reactionPill, shape)
            .border(2.dp, colors.reactionPillBorder, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = said }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(pillLabel(reactions), fontSize = 12.sp, lineHeight = PILL_LINE, color = colors.onChip, maxLines = 1)
    }
}

@Composable
internal fun pillHeight(): Dp = maxOf(PILL_HEIGHT, with(LocalDensity.current) { PILL_LINE.toDp() } + PILL_PAD_V * 2)

@Composable
internal fun rememberPillPop(total: Long): Modifier {
    val scale = remember { Animatable(1f) }
    var shown by remember { mutableLongStateOf(total) }
    LaunchedEffect(total) {
        if (total != shown) {
            shown = total
            if (total > 0) {
                scale.snapTo(PILL_POP_FROM)
                scale.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy))
            }
        }
    }
    return Modifier.graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }
}

private const val PILL_POP_FROM = 0.6f

/**
 * "😍👍🔥 5": up to three emoji in the order given (most used first), then the total when it is
 * more than one.
 */
internal fun pillLabel(reactions: List<ReactionChip>): String {
    val total = reactions.sumOf { it.count }
    val emoji = reactions.take(PILL_EMOJI).joinToString("") { it.emoji }
    return if (total > 1) "$emoji $total" else emoji
}

/**
 * Who reacted: "All" and one tab per emoji, each row the avatar, the name and the emoji. My
 * own row reads "You" with "Tap to remove", and a tap on it removes my reaction.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReactionsSheetView(sheet: ReactionsSheet, onRemoveMine: () -> Unit, onDismiss: () -> Unit) {
    val groups = sheet.reactors.groupBy { it.emoji }.entries.sortedByDescending { it.value.size }
    var tab by rememberSaveable(sheet.localId) { mutableStateOf(0) }
    val shown = if (tab == 0) sheet.reactors else groups.getOrNull(tab - 1)?.value.orEmpty()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Text(
                stringResource(Res.string.reactions_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            SecondaryScrollableTabRow(
                selectedTabIndex = tab.coerceAtMost(groups.size),
                edgePadding = 12.dp,
                // The sheet's own surface, not the tab row's default container.
                containerColor = Color.Transparent,
            ) {
                Tab(tab == 0, { tab = 0 }, text = { Text(stringResource(Res.string.reactions_all, sheet.reactors.size)) })
                groups.forEachIndexed { i, (emoji, people) ->
                    Tab(tab == i + 1, { tab = i + 1 }, text = { Text("$emoji ${people.size}") })
                }
            }
            LazyColumn {
                items(shown, key = { it.userId }) { reactor -> ReactorRow(reactor, onRemoveMine) }
            }
        }
    }
}

@Composable
private fun ReactorRow(reactor: Reactor, onRemoveMine: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (reactor.mine) Modifier.clickable(onClick = onRemoveMine) else Modifier)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(reactor.name, reactor.avatarUrl, size = 40.dp)
        Column(Modifier.weight(1f)) {
            Text(
                if (reactor.mine) stringResource(Res.string.quote_you) else reactor.name.orEmpty(),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (reactor.mine) {
                Text(
                    stringResource(Res.string.reactions_tap_to_remove),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(4.dp))
        Text(reactor.emoji, fontSize = 22.sp)
    }
}

private val BAR_GAP = 8.dp
private val BAR_CELL = 46.dp
private val PICKER_HEIGHT = 360.dp
internal val PILL_HEIGHT = 20.dp
private val PILL_LINE = 14.sp
private val PILL_PAD_V = 3.dp
private const val PILL_EMOJI = 3
