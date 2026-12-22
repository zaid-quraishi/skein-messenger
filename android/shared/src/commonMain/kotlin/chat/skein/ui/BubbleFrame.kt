package chat.skein.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.skein.resources.Res
import chat.skein.resources.deleted_account
import chat.skein.resources.meta_disappearing
import chat.skein.resources.meta_mine
import chat.skein.resources.meta_mine_deleted
import chat.skein.resources.meta_mine_failed
import chat.skein.resources.meta_mine_queued
import chat.skein.resources.meta_not_sent
import chat.skein.resources.meta_starred
import chat.skein.resources.meta_state_delivered
import chat.skein.resources.meta_state_read
import chat.skein.resources.meta_state_sent
import chat.skein.resources.meta_theirs
import chat.skein.resources.meta_theirs_from
import chat.skein.resources.status_edited
import org.jetbrains.compose.resources.stringResource

// The bubble's frame pieces: the corner table, the meta — edited, star, timer, time, tick —
// and the pills a frameless message and a captionless picture carry it in.

/** Test tags on the bubble's parts, read by the compose tests' bounds and pixel checks. */
internal object BubbleTags {
    const val BUBBLE = "bubble"
    const val META = "meta"
    const val MEDIA = "media"
    const val META_PILL = "metaPill"
    const val TICK = "tick"
    const val SYSTEM_PILL = "systemPill"
    const val QUOTE = "quote"
}

/** Test tags on the transcript's own chrome. */
internal object TranscriptTags {
    const val UNREAD_DIVIDER = "unreadDivider"
    const val LATEST_BUTTON = "latestButton"
    const val LATEST_BADGE = "latestBadge"
    const val FLOATING_DAY = "floatingDay"
    const val DAY_BREAK = "dayBreak"
    const val NOTICE = "notice"
}

/**
 * The five send states, read from `sendState` and `tick` and nothing else, so neither
 * uploading nor reacting nor starring can ever introduce a sixth ([metaTickFor]).
 */
internal enum class MetaTick { Queued, Sent, Delivered, Read, Failed }

internal fun metaTickFor(sendState: SendState, tick: Tick): MetaTick = when {
    sendState == SendState.Failed -> MetaTick.Failed
    sendState == SendState.Queued -> MetaTick.Queued
    tick == Tick.Read -> MetaTick.Read
    tick == Tick.Delivered -> MetaTick.Delivered
    else -> MetaTick.Sent
}

internal data class TickVisual(val icon: ImageVector, val color: Color)

internal fun tickVisual(state: MetaTick, colors: SkeinBubbleColors, onFill: Boolean, error: Color, tint: Color? = null): TickVisual {
    val meta = if (onFill) colors.mineMeta else colors.theirsMeta
    val visual = when (state) {
        MetaTick.Queued -> TickVisual(Icons.Outlined.Schedule, meta)

        MetaTick.Sent -> TickVisual(Icons.Filled.Done, meta)

        MetaTick.Delivered -> TickVisual(Icons.Filled.DoneAll, meta)

        MetaTick.Read -> TickVisual(Icons.Filled.DoneAll, colors.tickRead)

        // On my own fill the error red disappears; off it, it passes.
        MetaTick.Failed -> TickVisual(Icons.Filled.Error, if (onFill) colors.failedOnMine else error)
    }
    return if (tint != null) visual.copy(color = tint) else visual
}

/** The tick as a 16dp icon, reusable wherever "my last message" is drawn. */
@Composable
internal fun TickIcon(state: MetaTick, colors: SkeinBubbleColors, onFill: Boolean, tint: Color? = null) {
    val visual = tickVisual(state, colors, onFill, MaterialTheme.colorScheme.error, tint)
    Icon(visual.icon, contentDescription = null, tint = visual.color, modifier = Modifier.size(TICK_SIZE).testTag(BubbleTags.TICK))
}

@Composable
internal fun BubbleMeta(bubble: Bubble, modifier: Modifier = Modifier, onScrim: Boolean = false) {
    val colors = LocalBubbleColors.current
    val meta = if (onScrim) {
        Color.White
    } else if (bubble.mine) {
        colors.mineMeta
    } else {
        colors.theirsMeta
    }
    val live = !bubble.deleted
    val tick = if (bubble.mine && live) metaTickFor(bubble.sendState, bubble.tick) else null
    val description = metaDescription(bubble, tick)
    Row(
        modifier.testTag(BubbleTags.META).clearAndSetSemantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val style = MaterialTheme.typography.labelSmall.merge(META_STYLE).copy(color = meta)
        if (bubble.edited && live) {
            Text(stringResource(Res.string.status_edited), style = style)
            Spacer(Modifier.width(4.dp))
        }
        // The private mark and the disappearing mark: outside the tick, so neither introduces
        // a sixth send state; never on a tombstone, which has nothing left.
        if (bubble.starred && live) {
            Icon(Icons.Filled.Star, contentDescription = null, tint = meta, modifier = Modifier.size(MARK_SIZE))
            Spacer(Modifier.width(3.dp))
        }
        if (bubble.expiresAt != null && live) {
            Icon(Icons.Filled.Timer, contentDescription = null, tint = meta, modifier = Modifier.size(MARK_SIZE))
            Spacer(Modifier.width(3.dp))
        }
        // The time, on every bubble including tombstones: a message with no visible moment is
        // unplaceable the day after it was sent.
        Text(bubbleStamp(bubble.createdAt), style = style)
        if (tick != null) {
            Spacer(Modifier.width(3.dp))
            val readOnScrim = onScrim && tick != MetaTick.Read && tick != MetaTick.Failed
            TickIcon(tick, colors, onFill = true, tint = if (readOnScrim) Color.White else null)
            if (tick == MetaTick.Failed) {
                Spacer(Modifier.width(2.dp))
                // Always on my own fill, its pill, or a picture's scrim.
                Text(stringResource(Res.string.meta_not_sent), style = style.copy(color = colors.failedOnMine))
            }
        }
    }
}

/**
 * Whether the bubble this meta belongs to has its sender's name drawn over it. `BubbleRow`
 * provides it, so every meta inside the row, framed, frameless or on a picture, knows.
 */
internal val LocalSenderNamed = compositionLocalOf { false }

@Composable
private fun metaDescription(bubble: Bubble, tick: MetaTick?): String {
    val time = bubbleStamp(bubble.createdAt)
    val from = when {
        LocalSenderNamed.current -> null
        bubble.senderDeleted -> stringResource(Res.string.deleted_account)
        else -> bubble.senderName
    }
    val base = when {
        tick == MetaTick.Queued -> stringResource(Res.string.meta_mine_queued, time)

        tick == MetaTick.Failed -> stringResource(Res.string.meta_mine_failed, time)

        tick != null -> {
            val word = when (tick) {
                MetaTick.Delivered -> Res.string.meta_state_delivered
                MetaTick.Read -> Res.string.meta_state_read
                else -> Res.string.meta_state_sent
            }
            stringResource(Res.string.meta_mine, time, stringResource(word))
        }

        bubble.mine -> stringResource(Res.string.meta_mine_deleted, time)

        from != null -> stringResource(Res.string.meta_theirs_from, time, from)

        else -> stringResource(Res.string.meta_theirs, time)
    }
    val extras = buildList {
        if (bubble.edited && !bubble.deleted) add(stringResource(Res.string.status_edited))
        if (bubble.starred && !bubble.deleted) add(stringResource(Res.string.meta_starred))
        if (bubble.expiresAt != null && !bubble.deleted) add(stringResource(Res.string.meta_disappearing))
    }
    return (listOf(base) + extras).joinToString(", ")
}

@Composable
internal fun FramelessMetaPill(bubble: Bubble, modifier: Modifier = Modifier) {
    val colors = LocalBubbleColors.current
    val shape = RoundedCornerShape(8.dp)
    val fill = if (bubble.mine) colors.mineFill else colors.theirsFill
    BubbleMeta(
        bubble,
        modifier
            .testTag(BubbleTags.META_PILL)
            .clip(shape)
            .background(fill)
            .then(if (bubble.mine) Modifier else Modifier.border(1.dp, colors.theirsBorder, shape))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** A captionless picture's meta: a pill ON the picture, black at 70% with white text. */
@Composable
internal fun ScrimMetaPill(bubble: Bubble, modifier: Modifier = Modifier) {
    BubbleMeta(
        bubble,
        modifier
            .padding(6.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color.Black.copy(alpha = META_SCRIM_ALPHA))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        onScrim = true,
    )
}

/**
 * The picture pill's black, for a captionless picture and an album alike. 70%, not 45%: over a
 * white picture the read tick then measures 3.7:1 and the time 8.5:1, where 45% gave 1.5 and
 * 3.4. 60% reaches only 2.5 for the tick.
 */
internal const val META_SCRIM_ALPHA = 0.70f

internal data class BubbleCorners(val topLeft: Dp, val topRight: Dp, val bottomRight: Dp, val bottomLeft: Dp) {
    fun shape(): Shape = AbsoluteRoundedCornerShape(topLeft, topRight, bottomRight, bottomLeft)

    /** The same corners, [inset] smaller: a picture drawn [inset] inside its bubble. */
    fun inner(inset: Dp): Shape = AbsoluteRoundedCornerShape(
        (topLeft - inset).coerceAtLeast(2.dp),
        (topRight - inset).coerceAtLeast(2.dp),
        (bottomRight - inset).coerceAtLeast(2.dp),
        (bottomLeft - inset).coerceAtLeast(2.dp),
    )
}

/**
 * The tucked 4dp corner is Skein's tail, on the last bubble of a run, the one beside the
 * avatar; the corners on the sender's side follow the run position, and theirs is mine's
 * mirror.
 */
internal fun bubbleShape(run: RunPosition, mine: Boolean, rtl: Boolean): BubbleCorners {
    val top = if (run == RunPosition.Single || run == RunPosition.First) ROUND else JOINED
    val bottom = if (run == RunPosition.Single || run == RunPosition.Last) TUCKED else JOINED
    val senderOnRight = mine != rtl
    return if (senderOnRight) BubbleCorners(ROUND, top, bottom, ROUND) else BubbleCorners(top, ROUND, ROUND, bottom)
}

internal fun jumboFontSize(count: Int): TextUnit = when (count) {
    1 -> 48.sp
    2 -> 40.sp
    else -> 32.sp
}

/**
 * A poll bar's track and fill: the track is the content colour at 15%, the fill the side's
 * accent — `tickRead` on mine, the poll author's name colour on theirs.
 */
internal fun pollBarColors(mine: Boolean, accent: Color, colors: SkeinBubbleColors): Pair<Color, Color> =
    if (mine) colors.onMine.copy(alpha = 0.15f) to colors.tickRead else colors.onTheirs.copy(alpha = 0.15f) to accent

private val ROUND = 18.dp
private val JOINED = 6.dp
private val TUCKED = 4.dp
private val TICK_SIZE = 16.dp
private val MARK_SIZE = 12.dp

/** 12sp Medium with tabular figures, so a column of times lines up. */
private val META_STYLE = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum", lineHeight = 16.sp)
