package chat.skein.call

import chat.skein.net.SocketEvent

/**
 * The client half of the call lifecycle — a pure reducer over REST results and socket frames,
 * JVM-tested with no media and no Compose.
 *
 * The server row is the referee; this machine only ever converges on what the server says. That
 * is why every transition that could race carries the collapse rule in the reducer itself: a
 * 409 from any verb resolves by adopting the server's reported state, and `answered elsewhere`
 * is nothing but the `call.answer` frame observed while we are ringing as callee on a device
 * that did not answer.
 */
sealed interface CallState {
    data object Idle : CallState

    /** We placed it; nobody has answered. [video] is the call's kind. */
    data class OutgoingRinging(val callId: Long, val cid: String, val peerName: String, val video: Boolean) : CallState

    /** Someone is calling this device. */
    data class IncomingRinging(val callId: Long, val cid: String, val callerName: String, val offerSdp: String, val video: Boolean) :
        CallState

    data class Active(val callId: Long, val cid: String, val peerName: String, val startedAtMillis: Long, val video: Boolean) : CallState

    data class Ended(val callId: Long, val reason: String) : CallState
}

/** What the reducer asks the platform to do as a side effect of a transition. */
sealed interface CallEffect {
    /** Apply the peer's SDP answer to the outgoing peer connection. */
    data class ApplyAnswer(val sdp: String) : CallEffect

    /** Feed a relayed ICE candidate to the live peer connection. */
    data class AddIce(val candidate: String) : CallEffect

    /** Tear the media down; the call is over for the named reason. */
    data class Teardown(val reason: String) : CallEffect

    /** Another of this user's devices answered; stop ringing quietly. */
    data object StopRingingElsewhere : CallEffect
}

data class CallTransition(val state: CallState, val effects: List<CallEffect> = emptyList())

object CallMachine {

    /**
     * Frames observed while in [state]. [me] is this account's user id: an offer whose caller
     * is me is my OWN outgoing call echoed to my other devices — it never rings.
     */
    fun onFrame(state: CallState, me: String, event: SocketEvent, nowMillis: Long): CallTransition = when (event) {
        is SocketEvent.CallOffer -> when {
            event.callerUserId == me -> CallTransition(state)

            // my own outgoing, echoed
            state is CallState.Idle ->
                CallTransition(
                    CallState.IncomingRinging(
                        event.callId,
                        event.conversationId,
                        event.callerName,
                        event.sdp,
                        video = event.kind == "video",
                    ),
                )

            else -> CallTransition(state)
        }

        is SocketEvent.CallAnswer -> when {
            state is CallState.OutgoingRinging && state.callId == event.callId ->
                CallTransition(
                    CallState.Active(state.callId, state.cid, state.peerName, nowMillis, state.video),
                    listOf(CallEffect.ApplyAnswer(event.sdp)),
                )

            // We are ringing as callee and somebody (not this device) answered.
            state is CallState.IncomingRinging && state.callId == event.callId ->
                CallTransition(CallState.Idle, listOf(CallEffect.StopRingingElsewhere))

            else -> CallTransition(state)
        }

        is SocketEvent.CallIce ->
            if (hasPeerConnection(state, event.callId)) {
                CallTransition(state, listOf(CallEffect.AddIce(event.candidate)))
            } else {
                CallTransition(state)
            }

        is SocketEvent.CallEnd -> when {
            currentCallId(state) != event.callId -> CallTransition(state)

            /*
             * The first terminal reason stands. The web reducer carries the identical line
             * (`web/src/call/banner.ts`, `call.end` arm) and the two clients must not disagree
             * about whether a sentence survives long enough to be read.
             */
            state is CallState.Ended -> CallTransition(state)

            else -> CallTransition(
                CallState.Ended(event.callId, event.reason),
                listOf(CallEffect.Teardown(event.reason)),
            )
        }

        else -> CallTransition(state)
    }

    /**
     * Whether [state] holds a peer connection that a relayed candidate for [callId] can be fed
     * to — the ICE arm's admission rule, as a named predicate rather than a four-term condition.
     *
     * It is deliberately NOT [currentCallId]`(state) == callId`, which is the shape a reader
     * shortening this would reach for, and it would be wrong in both directions. Media exists
     * from the moment we place a call ([CallState.OutgoingRinging]) and lives on through
     * [CallState.Active]; while we are ringing as CALLEE there is no peer connection yet — the
     * answer has not been built — and once a call is [CallState.Ended] there is none any more.
     * Both of those states carry a call id, so a candidate arriving in either is dropped rather
     * than queued or applied to nothing.
     *
     * Extracted for [onFrame]'s sake as well: it sat exactly on detekt's `ComplexCondition`
     * ceiling, and a `when` over the two states that own media says the same thing with no
     * boolean algebra to re-derive.
     */
    private fun hasPeerConnection(state: CallState, callId: Long): Boolean = when (state) {
        is CallState.Active -> state.callId == callId
        is CallState.OutgoingRinging -> state.callId == callId
        else -> false
    }

    /** A verb's 409 carried the server's current state: adopt it. */
    fun onConflict(state: CallState, serverState: String?, serverReason: String?): CallTransition {
        val id = currentCallId(state) ?: return CallTransition(CallState.Idle)
        return when (serverState) {
            "ended" -> CallTransition(
                CallState.Ended(id, serverReason ?: "failed"),
                listOf(CallEffect.Teardown(serverReason ?: "failed")),
            )

            // active but not ours to hold (e.g. our late answer lost): leave the surface.
            else -> CallTransition(CallState.Idle, listOf(CallEffect.StopRingingElsewhere))
        }
    }

    fun currentCallId(state: CallState): Long? = when (state) {
        is CallState.Idle -> null
        is CallState.OutgoingRinging -> state.callId
        is CallState.IncomingRinging -> state.callId
        is CallState.Active -> state.callId
        is CallState.Ended -> state.callId
    }
}
