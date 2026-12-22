package chat.skein.call

import chat.skein.net.SocketEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CallMachineTest {

    private val offer = SocketEvent.CallOffer("7", 41L, "u9", "Asha", "sdp-offer", kind = "voice")

    @Test
    fun `an offer rings an idle device`() {
        val t = CallMachine.onFrame(CallState.Idle, me = "me", event = offer, nowMillis = 1_000)
        val s = assertIs<CallState.IncomingRinging>(t.state)
        assertEquals(41L, s.callId)
        assertEquals("Asha", s.callerName)
        assertEquals("sdp-offer", s.offerSdp)
        assertTrue(t.effects.isEmpty())
    }

    @Test
    fun `my own outgoing offer echoed to this device never rings`() {
        val mine = offer.copy(callerUserId = "me")
        val t = CallMachine.onFrame(CallState.Idle, me = "me", event = mine, nowMillis = 0)
        assertIs<CallState.Idle>(t.state)
    }

    @Test
    fun `an offer over an existing call surface is stale and ignored`() {
        val active = CallState.Active(9L, "3", "Ravi", 0, video = false)
        val t = CallMachine.onFrame(active, me = "me", event = offer, nowMillis = 0)
        assertEquals(active, t.state)
    }

    @Test
    fun `the answer activates the outgoing call and applies the sdp`() {
        val outgoing = CallState.OutgoingRinging(41L, "7", "Asha", video = false)
        val t = CallMachine.onFrame(outgoing, "me", SocketEvent.CallAnswer("7", 41L, "sdp-answer", "u9"), 5_000)
        val s = assertIs<CallState.Active>(t.state)
        assertEquals(5_000, s.startedAtMillis)
        assertEquals(listOf(CallEffect.ApplyAnswer("sdp-answer")), t.effects)
    }

    @Test
    fun `an answer observed while ringing as callee is answered-elsewhere`() {
        val ringing = CallState.IncomingRinging(41L, "7", "Asha", "sdp", video = false)
        val t = CallMachine.onFrame(ringing, "me", SocketEvent.CallAnswer("7", 41L, "sdp-answer", "me"), 0)
        assertIs<CallState.Idle>(t.state)
        assertEquals(listOf<CallEffect>(CallEffect.StopRingingElsewhere), t.effects)
    }

    @Test
    fun `ice reaches only the call it names, while it is live`() {
        val active = CallState.Active(41L, "7", "Asha", 0, video = false)
        val hit = CallMachine.onFrame(active, "me", SocketEvent.CallIce("7", 41L, "cand", "u9"), 0)
        assertEquals(listOf<CallEffect>(CallEffect.AddIce("cand")), hit.effects)

        val miss = CallMachine.onFrame(active, "me", SocketEvent.CallIce("7", 99L, "cand", "u9"), 0)
        assertTrue(miss.effects.isEmpty())

        val idle = CallMachine.onFrame(CallState.Idle, "me", SocketEvent.CallIce("7", 41L, "cand", "u9"), 0)
        assertTrue(idle.effects.isEmpty())
    }

    @Test
    fun `the end frame tears down whichever side observes it`() {
        val active = CallState.Active(41L, "7", "Asha", 0, video = false)
        val t = CallMachine.onFrame(active, "me", SocketEvent.CallEnd("7", 41L, "completed"), 0)
        val s = assertIs<CallState.Ended>(t.state)
        assertEquals("completed", s.reason)
        assertEquals(listOf<CallEffect>(CallEffect.Teardown("completed")), t.effects)

        // …and an end for some other call changes nothing.
        val other = CallMachine.onFrame(active, "me", SocketEvent.CallEnd("7", 99L, "completed"), 0)
        assertEquals(active, other.state)
    }

    @Test
    fun `a later end frame never overwrites a reason this device decided`() {
        val refused = CallState.Ended(41L, RelayPolicy.UNAVAILABLE_REASON)

        val cancelled = CallMachine.onFrame(refused, "me", SocketEvent.CallEnd("7", 41L, "cancelled"), 0)

        assertEquals(refused, cancelled.state, "the first terminal reason stands")
        // Nothing to tear down either: the media was closed on the way into Ended.
        assertTrue(cancelled.effects.isEmpty())

        // The same for the referee's `missed`, which is what arrives when the overlay was
        // never composed to acknowledge the card away.
        val missed = CallMachine.onFrame(refused, "me", SocketEvent.CallEnd("7", 41L, "missed"), 0)
        assertEquals(refused, missed.state)
    }

    @Test
    fun `a 409 collapses to the server's truth`() {
        val ringing = CallState.IncomingRinging(41L, "7", "Asha", "sdp", video = false)

        val ended = CallMachine.onConflict(ringing, "ended", "declined")
        val s = assertIs<CallState.Ended>(ended.state)
        assertEquals("declined", s.reason)

        // Active-but-not-ours (our late answer lost): leave the surface quietly.
        val lost = CallMachine.onConflict(ringing, "active", null)
        assertIs<CallState.Idle>(lost.state)
        assertEquals(listOf<CallEffect>(CallEffect.StopRingingElsewhere), lost.effects)
    }

    @Test
    fun `a video offer rings as video`() {
        val video = offer.copy(kind = "video")
        val t = CallMachine.onFrame(CallState.Idle, me = "me", event = video, nowMillis = 0)
        val s = assertIs<CallState.IncomingRinging>(t.state)
        assertTrue(s.video)
    }

    @Test
    fun `video-ness survives the answer into the active state`() {
        val outgoing = CallState.OutgoingRinging(41L, "7", "Asha", video = true)
        val t = CallMachine.onFrame(outgoing, "me", SocketEvent.CallAnswer("7", 41L, "sdp-answer", "u9"), 5_000)
        val s = assertIs<CallState.Active>(t.state)
        assertTrue(s.video)
    }
}
