package chat.skein.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceGestureTest {

    private fun run(vararg events: VoiceEvent): Pair<VoiceGesture, List<VoiceEffect>> {
        var gesture = VoiceGesture()
        val effects = mutableListOf<VoiceEffect>()
        events.forEach { event ->
            val (next, effect) = gesture.on(event)
            gesture = next
            if (effect != null) effects += effect
        }
        return gesture to effects
    }

    @Test
    fun `a release at 1_2 seconds sends`() {
        val (gesture, effects) = run(VoiceEvent.Press, VoiceEvent.Started(at = 1_000), VoiceEvent.Release(at = 2_200))
        assertEquals(VoicePhase.Idle, gesture.phase)
        assertEquals(listOf(VoiceEffect.Start, VoiceEffect.Recording, VoiceEffect.StopAndSend), effects)
    }

    @Test
    fun `a release at 0_5 seconds cancels and hints`() {
        val (gesture, effects) = run(VoiceEvent.Press, VoiceEvent.Started(at = 1_000), VoiceEvent.Release(at = 1_500))
        assertEquals(VoicePhase.Idle, gesture.phase)
        assertEquals(VoiceEffect.CancelAndHint, effects.last())
    }

    @Test
    fun `a slide of 130dp to the left cancels`() {
        val (gesture, effects) = run(
            VoiceEvent.Press,
            VoiceEvent.Started(at = 0),
            VoiceEvent.Move(dx = -60f, dy = 0f),
            VoiceEvent.Move(dx = -130f, dy = -5f),
        )
        assertEquals(VoicePhase.Idle, gesture.phase)
        assertEquals(VoiceEffect.SlideCancel, effects.last())
        // The finger lifting afterwards sends nothing.
        assertEquals(null, gesture.on(VoiceEvent.Release(at = 5_000)).second)
    }

    @Test
    fun `a slide of 80dp up locks, and the release then leaves it recording`() {
        val (gesture, effects) = run(VoiceEvent.Press, VoiceEvent.Started(at = 0), VoiceEvent.Move(dx = 0f, dy = -80f))
        assertEquals(VoicePhase.Locked, gesture.phase)
        assertEquals(VoiceEffect.Lock, effects.last())
        val (after, effect) = gesture.on(VoiceEvent.Release(at = 300))
        assertEquals(VoicePhase.Locked, after.phase)
        assertEquals(null, effect)
    }

    @Test
    fun `a move short of both thresholds is followed`() {
        val (gesture, effects) = run(VoiceEvent.Press, VoiceEvent.Started(at = 0), VoiceEvent.Move(dx = -40f, dy = -20f))
        assertEquals(VoicePhase.Held, gesture.phase)
        assertEquals(-40f, gesture.dx)
        assertEquals(listOf(VoiceEffect.Start, VoiceEffect.Recording), effects)
    }

    @Test
    fun `a release before the recorder started records nothing, even when it starts later`() {
        val (released, effects) = run(VoiceEvent.Press, VoiceEvent.Release(at = 200))
        assertEquals(VoicePhase.Idle, released.phase)
        assertEquals(listOf(VoiceEffect.Start, VoiceEffect.Hint), effects, "nothing is sent")

        val (after, effect) = released.on(VoiceEvent.Started(at = 4_000))
        assertEquals(VoicePhase.Idle, after.phase)
        assertEquals(VoiceEffect.Cancel, effect, "the late recorder is cancelled at once")
        assertEquals(null, after.on(VoiceEvent.Started(at = 9_000)).second, "and only once")
    }

    @Test
    fun `a new press forgets an earlier early release`() {
        val (released, _) = run(VoiceEvent.Press, VoiceEvent.Release(at = 200))
        val (gesture, effects) = run(VoiceEvent.Press, VoiceEvent.Started(at = 0))
        assertEquals(VoicePhase.Held, gesture.phase)
        assertEquals(VoiceEffect.Recording, effects.last())
        val (pressedAgain, _) = released.on(VoiceEvent.Press)
        assertEquals(VoiceEffect.Recording, pressedAgain.on(VoiceEvent.Started(at = 0)).second)
    }

    @Test
    fun `locked, the bin cancels, stop gives a draft, and send sends`() {
        val (locked, _) = run(VoiceEvent.Press, VoiceEvent.Started(at = 0), VoiceEvent.Move(dx = 0f, dy = -80f))
        assertEquals(VoiceEffect.Cancel, locked.on(VoiceEvent.Trash).second)
        assertEquals(VoiceEffect.Draft, locked.on(VoiceEvent.Stop).second)
        assertEquals(VoiceEffect.StopAndSend, locked.on(VoiceEvent.Send).second)
        listOf(VoiceEvent.Trash, VoiceEvent.Stop, VoiceEvent.Send).forEach {
            assertEquals(VoicePhase.Idle, locked.on(it).first.phase)
        }
    }

    @Test
    fun `an interrupted hold keeps the recording as a draft, never a send`() {
        val (held, _) = run(VoiceEvent.Press, VoiceEvent.Started(at = 0))
        val (after, effect) = held.on(VoiceEvent.Interrupted)
        assertEquals(VoicePhase.Idle, after.phase)
        assertEquals(VoiceEffect.Draft, effect)
    }

    @Test
    fun `a screen-reader activation records locked`() {
        val (gesture, effects) = run(VoiceEvent.AccessiblePress, VoiceEvent.Started(at = 0))
        assertEquals(VoicePhase.Locked, gesture.phase)
        assertEquals(listOf(VoiceEffect.Start, VoiceEffect.Recording), effects)
    }

    @Test
    fun `a failed start returns to idle and the next press starts again`() {
        val (idle, effect) = VoiceGesture(VoicePhase.Arming, lockOnStart = true).on(VoiceEvent.StartFailed)
        assertEquals(VoicePhase.Idle, idle.phase)
        assertEquals(null, effect)
        assertEquals(VoiceEffect.Start, idle.on(VoiceEvent.AccessiblePress).second)
        assertEquals(VoiceGesture(), VoiceGesture(cancelOnStart = true).on(VoiceEvent.StartFailed).first, "nothing is left to cancel")
        assertEquals(
            VoicePhase.Held,
            VoiceGesture(VoicePhase.Held).on(VoiceEvent.StartFailed).first.phase,
            "a running recording ignores it",
        )
    }

    @Test
    fun `a press while a start is pending adopts it`() {
        val (adopted, effect) = VoiceGesture(cancelOnStart = true).on(VoiceEvent.Press)
        assertEquals(VoiceGesture(VoicePhase.Arming), adopted)
        assertEquals(null, effect, "no second start")
        val (held, started) = adopted.on(VoiceEvent.Started(at = 0))
        assertEquals(VoicePhase.Held, held.phase)
        assertEquals(VoiceEffect.Recording, started)
        val (released, _) = adopted.on(VoiceEvent.Release(at = 100))
        assertEquals(VoiceEffect.Cancel, released.on(VoiceEvent.Started(at = 200)).second, "a lift before it started still cancels it")
        val (accessible, none) = VoiceGesture(cancelOnStart = true).on(VoiceEvent.AccessiblePress)
        assertEquals(VoiceGesture(VoicePhase.Arming, lockOnStart = true), accessible)
        assertEquals(null, none)
    }

    @Test
    fun `a screen reader's start survives the window losing focus`() {
        val (gesture, effects) = run(VoiceEvent.AccessiblePress, VoiceEvent.Interrupted, VoiceEvent.Started(at = 0))
        assertEquals(VoicePhase.Locked, gesture.phase)
        assertEquals(listOf(VoiceEffect.Start, VoiceEffect.Recording), effects)
        val (fingerGone, _) = run(VoiceEvent.Press, VoiceEvent.Interrupted)
        assertEquals(VoiceGesture(cancelOnStart = true), fingerGone, "a finger's start is still cancelled")
    }

    @Test
    fun `an unconsumed up releases, a consumed up cancels, and a finger down moves`() {
        assertEquals(PointerEnd.Release, pointerEnd(pressed = false, previousPressed = true, consumed = false))
        assertEquals(PointerEnd.Cancel, pointerEnd(pressed = false, previousPressed = true, consumed = true))
        assertEquals(PointerEnd.Move, pointerEnd(pressed = true, previousPressed = true, consumed = false))
        assertEquals(PointerEnd.Cancel, pointerEnd(pressed = false, previousPressed = false, consumed = false))
    }
}
