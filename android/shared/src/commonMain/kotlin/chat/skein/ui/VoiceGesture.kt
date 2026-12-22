package chat.skein.ui

/**
 * Where the mic's gesture is. `Arming` is the press before the recorder has started, which may
 * be long: the first press raises the microphone permission prompt.
 */
internal enum class VoicePhase { Idle, Arming, Held, Locked }

/**
 * What happens to the gesture: the finger, the recorder starting, and the locked bar's
 * buttons.
 */
internal sealed interface VoiceEvent {
    data object Press : VoiceEvent

    /**
     * A screen reader's activation: a hold cannot be performed, so the recording starts
     * locked.
     */
    data object AccessiblePress : VoiceEvent

    /** The recorder is running, at [at] on the monotonic clock. */
    data class Started(val at: Long) : VoiceEvent

    /** The finger's offset from where it went down, in dp, toward the start edge negative. */
    data class Move(val dx: Float, val dy: Float) : VoiceEvent

    data class Release(val at: Long) : VoiceEvent

    /**
     * The pointer stream ended with no release: the window cancelled the touch (a consumed up,
     * [pointerEnd]), or the button left the screen (the gesture's coroutine was cancelled). Or
     * the window lost focus with the finger still down: the notification shade or a system
     * dialog, which cancel nothing, so the lift that follows is not a release. Arming or held
     * only; a locked recording ignores it.
     */
    data object Interrupted : VoiceEvent

    /**
     * The recorder did not start: the permission was refused, the microphone was busy, or the
     * composer was not free. The press ends; the next one starts afresh.
     */
    data object StartFailed : VoiceEvent

    data object Trash : VoiceEvent

    data object Stop : VoiceEvent

    data object Send : VoiceEvent
}

/**
 * What the screen does for a transition: the recorder calls, the hint, and the haptics.
 */
internal enum class VoiceEffect {
    /** `startRecording`. */
    Start,

    /** The recorder is running: the `LongPress` haptic. */
    Recording,

    /** "Hold to record, release to send". */
    Hint,

    /** `stopRecordingAndSend`. */
    StopAndSend,

    /** `cancelRecording`. */
    Cancel,

    /** `cancelRecording`, and the hint: the hold was too short to be a message. */
    CancelAndHint,

    /** `cancelRecording` by the slide: the `Reject` haptic. */
    SlideCancel,

    /** Locked: the `GestureThresholdActivate` haptic. */
    Lock,

    Draft,
}

internal const val VOICE_CANCEL_DP = 120f
internal const val VOICE_LOCK_DP = 72f
internal const val VOICE_MIN_MS = 1_000L

/**
 * The mic's gesture, pure: the pointer handler feeds it [VoiceEvent]s and performs the
 * [VoiceEffect] each one returns.
 *
 * [cancelOnStart] is the release that came before the recorder started. The recorder starts
 * whenever `startVoice` returns, after a permission prompt long after the finger lifted, so the
 * gesture remembers the release and cancels that recorder the moment it starts: nothing records
 * behind the user's back. [lockOnStart] is a screen reader's start, which records locked.
 */
internal data class VoiceGesture(
    val phase: VoicePhase = VoicePhase.Idle,
    val startedAt: Long = 0,
    val dx: Float = 0f,
    val dy: Float = 0f,
    val cancelOnStart: Boolean = false,
    val lockOnStart: Boolean = false,
) {
    fun on(event: VoiceEvent): Pair<VoiceGesture, VoiceEffect?> = when (phase) {
        VoicePhase.Idle -> idle(event)
        VoicePhase.Arming -> arming(event)
        VoicePhase.Held -> held(event)
        VoicePhase.Locked -> locked(event)
    }

    private fun idle(event: VoiceEvent): Pair<VoiceGesture, VoiceEffect?> = when {
        // A start is still pending: hold it, and ask for no other.
        event == VoiceEvent.Press && cancelOnStart -> VoiceGesture(VoicePhase.Arming) to null

        event == VoiceEvent.AccessiblePress && cancelOnStart -> VoiceGesture(VoicePhase.Arming, lockOnStart = true) to null

        event == VoiceEvent.Press -> VoiceGesture(VoicePhase.Arming) to VoiceEffect.Start

        event == VoiceEvent.AccessiblePress -> VoiceGesture(VoicePhase.Arming, lockOnStart = true) to VoiceEffect.Start

        event is VoiceEvent.Started && cancelOnStart -> VoiceGesture() to VoiceEffect.Cancel

        // A start that failed after the release: nothing is left to cancel.
        event == VoiceEvent.StartFailed -> VoiceGesture() to null

        else -> this to null
    }

    private fun arming(event: VoiceEvent): Pair<VoiceGesture, VoiceEffect?> = when (event) {
        is VoiceEvent.Started -> {
            val next = if (lockOnStart) VoicePhase.Locked else VoicePhase.Held
            VoiceGesture(next, startedAt = event.at) to VoiceEffect.Recording
        }

        is VoiceEvent.Release -> VoiceGesture(cancelOnStart = true) to VoiceEffect.Hint

        VoiceEvent.Interrupted -> if (lockOnStart) this to null else VoiceGesture(cancelOnStart = true) to null

        VoiceEvent.StartFailed -> VoiceGesture() to null

        else -> this to null
    }

    private fun held(event: VoiceEvent): Pair<VoiceGesture, VoiceEffect?> = when (event) {
        is VoiceEvent.Move -> when {
            event.dx <= -VOICE_CANCEL_DP -> VoiceGesture() to VoiceEffect.SlideCancel
            event.dy <= -VOICE_LOCK_DP -> copy(phase = VoicePhase.Locked, dx = 0f, dy = 0f) to VoiceEffect.Lock
            else -> copy(dx = event.dx.coerceAtMost(0f), dy = event.dy.coerceAtMost(0f)) to null
        }

        is VoiceEvent.Release ->
            VoiceGesture() to if (event.at - startedAt >= VOICE_MIN_MS) VoiceEffect.StopAndSend else VoiceEffect.CancelAndHint

        VoiceEvent.Interrupted -> VoiceGesture() to VoiceEffect.Draft

        else -> this to null
    }

    private fun locked(event: VoiceEvent): Pair<VoiceGesture, VoiceEffect?> = when (event) {
        VoiceEvent.Trash -> VoiceGesture() to VoiceEffect.Cancel
        VoiceEvent.Stop -> VoiceGesture() to VoiceEffect.Draft
        VoiceEvent.Send -> VoiceGesture() to VoiceEffect.StopAndSend
        else -> this to null
    }
}

/** How a touch on the mic moved on: still down, lifted, or cancelled. */
internal enum class PointerEnd { Move, Release, Cancel }

/**
 * Tells a lift from a cancel, as `waitForUpOrCancellation` does. A finger still down moves; an
 * up nothing has consumed, from a pointer that was down, is a release; anything else is a
 * cancel. Android delivers `ACTION_CANCEL` (the window lost, the home gesture, the screen off)
 * as an up that is already consumed, and does not cancel the gesture's coroutine, so a
 * pressed-false test alone read a cancel as a release and sent the note.
 */
internal fun pointerEnd(pressed: Boolean, previousPressed: Boolean, consumed: Boolean): PointerEnd = when {
    pressed -> PointerEnd.Move
    previousPressed && !consumed -> PointerEnd.Release
    else -> PointerEnd.Cancel
}
