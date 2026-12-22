package chat.skein.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import chat.skein.resources.Res
import chat.skein.resources.cd_voice_delete
import chat.skein.resources.cd_voice_lock
import chat.skein.resources.cd_voice_stop
import chat.skein.resources.voice_hold_hint
import chat.skein.resources.voice_slide_to_cancel
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

internal object VoiceTags {
    const val BAR = "voiceRecordingBar"
    const val LEVELS = "voiceLevelSlot"
    const val LOCK = "voiceLockPill"
}

/** The screen's half of the mic's gesture. */
@Stable
internal class VoiceControl(private val media: ComposerMedia) {
    /** The finger's offset in dp while held, toward the start edge negative. */
    var dx by mutableFloatStateOf(0f)
        private set
    var dy by mutableFloatStateOf(0f)
        private set

    /** The mic's own coordinates, for reading the finger in window space. */
    internal var coordinates: LayoutCoordinates? = null

    /**
     * The screen's cues for the finger's own events, carried out at once: haptics, the hint.
     */
    internal var cue: (VoiceEffect) -> Unit = {}

    fun on(event: VoiceEvent) {
        val next = media.onVoice(event, cue)
        dx = next.dx
        dy = next.dy
    }

    /**
     * Forgets a held offset once the gesture is over by any path (an interruption, a close).
     */
    internal fun rest() {
        dx = 0f
        dy = 0f
    }

    /** [local], a point in the mic's own space, in the window's. */
    internal fun toWindow(local: Offset): Offset = coordinates?.takeIf { it.isAttached }?.localToWindow(local) ?: local
}

/**
 * The gesture's adapter for [vm]'s composer, and its cues: the `LongPress` haptic when the
 * recorder runs, the lock's `GestureThresholdActivate`, the slide's `Reject`, and the hint.
 */
@Composable
internal fun rememberVoiceControl(vm: ConversationViewModel): VoiceControl {
    val media = vm.composerMedia
    val control = remember(media) { VoiceControl(media) }
    val notice = LocalNotice.current
    val hint = stringResource(Res.string.voice_hold_hint)
    val haptics = LocalHapticFeedback.current
    control.cue = { cue ->
        when (cue) {
            VoiceEffect.Recording -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            VoiceEffect.Hint -> notice(hint)
            VoiceEffect.SlideCancel -> haptics.performHapticFeedback(HapticFeedbackType.Reject)
            VoiceEffect.Lock -> haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
            else -> Unit
        }
    }
    // The cues the controller raises on its own (the recorder starting after the press).
    LaunchedEffect(control) { media.voiceCues.collect { control.cue(it) } }
    val window = LocalWindowInfo.current
    LaunchedEffect(control, window) {
        snapshotFlow { window.isWindowFocused }.collect { focused -> if (!focused) control.on(VoiceEvent.Interrupted) }
    }
    return control
}

/**
 * The mic's pointer handler: a press, the finger's offset in dp (toward the start edge
 * negative, so a right-to-left layout slides right to cancel), and the release, read on the
 * monotonic clock. The finger is read in window coordinates, so the composer moving under a
 * still finger (the keyboard closing) is not a slide. A touch the window cancels arrives as an
 * up that is already consumed ([pointerEnd]); it, and a stream that ends with no release, are
 * an interruption, which keeps a draft. A screen reader's activation cannot hold, so it starts
 * a locked recording.
 */
internal fun Modifier.voiceGesture(control: VoiceControl, rtl: Boolean, now: () -> Long, label: String): Modifier = this
    .semantics(mergeDescendants = true) {
        role = Role.Button
        onClick(label) {
            control.on(VoiceEvent.AccessiblePress)
            true
        }
    }
    .onGloballyPositioned { control.coordinates = it }
    .pointerInput(control, rtl) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val downAt = control.toWindow(down.position)
            control.on(VoiceEvent.Press)
            var released = false
            try {
                var end = PointerEnd.Move
                while (end == PointerEnd.Move) {
                    // A stream that ends with no change for this pointer is a cancel too.
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                    end = change?.let { pointerEnd(it.pressed, it.previousPressed, it.isConsumed) } ?: PointerEnd.Cancel
                    when (end) {
                        PointerEnd.Move -> {
                            val moved = control.toWindow(requireNotNull(change).position) - downAt
                            val dx = (if (rtl) -moved.x else moved.x).toDp().value
                            control.on(VoiceEvent.Move(dx = dx, dy = moved.y.toDp().value))
                            change.consume()
                        }

                        PointerEnd.Release -> {
                            released = true
                            control.on(VoiceEvent.Release(now()))
                            change?.consume()
                        }

                        PointerEnd.Cancel -> Unit
                    }
                }
            } finally {
                if (!released) control.on(VoiceEvent.Interrupted)
            }
        }
    }

/**
 * The recording bar, over the pill's field row while held or locked, on the pill's own ground:
 * a pulsing red dot, the timer on the monotonic clock, [RecordingLevelSlot], and "‹ Slide to
 * cancel", which moves and fades with the finger, or, locked, the bin and the stop (the round
 * button is the send).
 */
@Composable
internal fun RecordingBar(control: VoiceControl, gesture: VoiceGesture, now: () -> Long, modifier: Modifier = Modifier) {
    val locked = gesture.phase == VoicePhase.Locked
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(gesture.startedAt) {
        while (true) {
            elapsed = now() - gesture.startedAt
            delay(TIMER_TICK_MS)
        }
    }
    // How far the label may travel toward the timer: the free space between them.
    var room by remember { mutableIntStateOf(0) }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.heightIn(min = 48.dp).testTag(VoiceTags.BAR),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
            if (locked) {
                IconButton({ control.on(VoiceEvent.Trash) }) {
                    Icon(Icons.Outlined.Delete, stringResource(Res.string.cd_voice_delete), tint = MaterialTheme.colorScheme.error)
                }
            } else {
                Spacer(Modifier.width(12.dp))
            }
            RecordingDot()
            Spacer(Modifier.width(8.dp))
            Text(recordingTime(elapsed), style = MaterialTheme.typography.bodyLarge)
            RecordingLevelSlot(Modifier.weight(1f).height(24.dp).padding(horizontal = 8.dp).onSizeChanged { room = it.width })
            if (locked) {
                IconButton({ control.on(VoiceEvent.Stop) }) {
                    Icon(Icons.Filled.Stop, stringResource(Res.string.cd_voice_stop), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                SlideToCancel(dx = { control.dx }, room = { room })
            }
        }
    }
}

@Composable
internal fun RecordingLevelSlot(modifier: Modifier = Modifier) {
    Box(modifier.testTag(VoiceTags.LEVELS))
}

/**
 * The red dot, pulsing in its own layer, so the pulse redraws it and recomposes nothing.
 */
@Composable
private fun RecordingDot() {
    val reduceMotion = rememberReduceMotion()
    val pulse = if (reduceMotion) {
        null
    } else {
        rememberInfiniteTransition(label = "recordingDot").animateFloat(
            initialValue = 1f,
            targetValue = DOT_DIM,
            animationSpec = infiniteRepeatable(tween(DOT_PULSE_MS), RepeatMode.Reverse),
            label = "recordingDotAlpha",
        )
    }
    Box(
        Modifier.size(10.dp)
            .graphicsLayer { alpha = pulse?.value ?: 1f }
            .background(MaterialTheme.colorScheme.error, CircleShape),
    )
}

@Composable
private fun SlideToCancel(dx: () -> Float, room: () -> Int) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .graphicsLayer {
                val slide = dx().coerceAtMost(0f)
                alpha = 1f - (-slide / VOICE_CANCEL_DP).coerceIn(0f, 1f)
                val travel = with(density) { slide.dp.toPx() }.coerceAtLeast(-room().toFloat())
                translationX = if (rtl) -travel else travel
            }
            .padding(end = SLIDE_LABEL_END),
    ) {
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            stringResource(Res.string.voice_slide_to_cancel),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun VoiceLockPill(dy: () -> Float, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 2.dp,
        modifier = modifier.width(40.dp).testTag(VoiceTags.LOCK),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(vertical = 8.dp)) {
            Icon(Icons.Filled.Lock, stringResource(Res.string.cd_voice_lock), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(
                Icons.Filled.KeyboardArrowUp,
                null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = LIFT_DP.dp).graphicsLayer {
                    val lift = (-dy() / VOICE_LOCK_DP).coerceIn(0f, 1f)
                    alpha = 1f - lift / 2f
                    translationY = -(LIFT_DP * lift).dp.toPx()
                },
            )
        }
    }
}

/** `m:ss`, from milliseconds. */
internal fun recordingTime(elapsedMs: Long): String {
    val seconds = (elapsedMs.coerceAtLeast(0) / 1_000).toInt()
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

private const val TIMER_TICK_MS = 200L
private const val DOT_PULSE_MS = 1_000
private const val DOT_DIM = 0.2f
private const val LIFT_DP = 8f

/** The label's end padding: at rest it clears the grown mic by at least 8dp. */
private val SLIDE_LABEL_END = 14.dp
