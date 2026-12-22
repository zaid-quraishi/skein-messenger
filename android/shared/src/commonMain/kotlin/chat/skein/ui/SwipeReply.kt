package chat.skein.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

@Stable
internal class SwipeReply {
    /** How far the row has moved toward the end, in px. */
    var offset by mutableFloatStateOf(0f)
        internal set

    /** 0 at rest, 1 at the threshold: how much of the reply icon shows. */
    var progress by mutableFloatStateOf(0f)
        internal set

    /** The finger's own travel this drag, before resistance, and whether the haptic fired. */
    internal var travel = 0f
    internal var fired = false

    internal var modifier: Modifier = Modifier
}

@Composable
internal fun rememberSwipeReply(onReply: (() -> Unit)?): SwipeReply? {
    val swipe = remember { SwipeReply() }
    val reply by rememberUpdatedState(onReply)
    val haptics = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val threshold = with(LocalDensity.current) { THRESHOLD.toPx() }
    val cap = with(LocalDensity.current) { CAP.toPx() }
    val state = rememberDraggableState { delta ->
        swipe.travel = (swipe.travel + delta).coerceAtLeast(0f)
        swipe.offset = resisted(swipe.travel, threshold, cap)
        swipe.progress = (swipe.offset / threshold).coerceIn(0f, 1f)
        if (!swipe.fired && swipe.offset >= threshold) {
            swipe.fired = true
            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
        }
    }
    swipe.modifier = Modifier.draggable(
        state = state,
        orientation = Orientation.Horizontal,
        enabled = onReply != null,
        reverseDirection = rtl,
        onDragStopped = {
            if (swipe.offset >= threshold) reply?.invoke()
            swipe.travel = 0f
            swipe.fired = false
            animate(swipe.offset, 0f, animationSpec = spring(dampingRatio = SPRING_DAMPING)) { value, _ ->
                swipe.offset = value
                swipe.progress = (value / threshold).coerceIn(0f, 1f)
            }
        },
    )
    return swipe.takeIf { onReply != null }
}

/** One for one up to the threshold, then half as far, and never past the cap. */
private fun resisted(travel: Float, threshold: Float, cap: Float): Float =
    if (travel <= threshold) travel else (threshold + (travel - threshold) / 2).coerceAtMost(cap)

/**
 * The reply icon behind a swiped row: fades and grows in with [progress], full at the
 * threshold. [progress] is read only in the layer, so a drag frame redraws the icon and
 * recomposes nothing; at rest it draws nothing, at alpha 0.
 */
@Composable
internal fun SwipeReplyIcon(progress: () -> Float, modifier: Modifier = Modifier) {
    Box(
        modifier
            .graphicsLayer {
                val shown = progress()
                alpha = shown
                scaleX = 0.5f + 0.5f * shown
                scaleY = 0.5f + 0.5f * shown
            }
            .size(32.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null, modifier = Modifier.size(24.dp))
    }
}

private val THRESHOLD = 64.dp
private val CAP = 96.dp
private const val SPRING_DAMPING = 0.7f
