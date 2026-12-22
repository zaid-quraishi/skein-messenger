package chat.skein.call

import chat.skein.net.SkeinApi
import chat.skein.net.SkeinApiException
import chat.skein.net.SocketEvent
import chat.skein.platform.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one object that runs a call: folds frames and verb results through [CallMachine], owns
 * the media session, relays ICE, and exposes the one [state] the screen, the service and the
 * notification all render.
 *
 * App-scoped and singular — one call at a time is the server's rule, so it is this object's
 * rule too. Every mutation happens under [mutex]; WebRTC callbacks hop onto [scope] before
 * touching anything.
 */
class CallController(
    private val scope: CoroutineScope,
    private val api: SkeinApi,
    private val bus: CallBus,
    private val media: CallMediaPlatform,
    private val clock: Clock,
    private val me: () -> String?,
    private val ensureMedia: suspend (video: Boolean) -> Boolean = { true },
    /** "Protect my IP in calls", read from this device's own key/value store. */
    private val relayOnly: suspend () -> Boolean = { false },
    /**
     * `lock ∈ {Locked, Decoy}` — read fresh on every frame, never cached, for [relayOnly]'s
     * exact reason: a relock can happen between frames. The socket is off in both
     * [chat.skein.LockState.Locked] and [chat.skein.LockState.Decoy], so in practice this can
     * only ever see a new offer's frame arrive while this is true; an active or ringing call
     * already suppresses a relock (`AppContainer.relock`'s `callActive()` guard), so the two
     * states cannot overlap. Defaulted `{ false }` so every existing construction — every test
     * in this file included — is unchanged.
     */
    private val locked: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var session: CallMediaPlatform.Session? = null
    private var callId: Long? = null
    private val pendingLocalIce = mutableListOf<String>()
    private val pendingRemoteIce = mutableListOf<String>()
    private var collector: Job? = null

    /** Called once from app wiring; idempotent. */
    fun start() {
        if (collector != null) return
        collector = scope.launch {
            bus.frames.collect { frame -> mutex.withLock { onFrame(frame) } }
        }
    }

    fun place(cid: String, peerName: String, video: Boolean = false) {
        scope.launch {
            mutex.withLock {
                if (_state.value !is CallState.Idle && _state.value !is CallState.Ended) return@withLock
                if (!ensureMedia(video)) return@withLock // consent precedes capture
                // Decided before placeCall, so a call that cannot be protected is never placed
                // at all: no call id exists yet and there is nothing to end.
                val ice = when (val plan = icePlan()) {
                    RelayPolicy.Plan.Unavailable -> return@withLock relayUnavailable(id = null)
                    is RelayPolicy.Plan.Open -> plan.ice
                }
                val s = openSession(ice, video) ?: return@withLock
                if (video) s.setSpeaker(true)
                val offer = runCatching { s.createOffer() }.getOrElse {
                    chat.skein.ClientLog.sink("SkeinCall", "offer failed: ${it::class.simpleName}: ${it.message}")
                    return@withLock teardown("failed")
                }
                val placed = runCatching { api.placeCall(cid, offer, if (video) "video" else "voice") }.getOrElse {
                    return@withLock teardown("failed")
                }
                if (placed.state == "ended") {
                    // Busy: nothing rang, nothing to keep open.
                    session?.close()
                    session = null
                    _state.value = CallState.Ended(placed.callId ?: 0L, placed.reason ?: "busy")
                    return@withLock
                }
                callId = placed.callId
                _state.value = CallState.OutgoingRinging(placed.callId ?: return@withLock, cid, peerName, video)
                flushLocalIce()
            }
        }
    }

    fun answer() {
        scope.launch {
            mutex.withLock {
                val ringing = _state.value as? CallState.IncomingRinging ?: return@withLock
                if (!ensureMedia(ringing.video)) return@withLock // stays ringing; the user can tap again
                val ice = when (val plan = icePlan()) {
                    RelayPolicy.Plan.Unavailable -> return@withLock relayUnavailable(ringing.callId)
                    is RelayPolicy.Plan.Open -> plan.ice
                }
                val s = openSession(ice, ringing.video) ?: return@withLock
                if (ringing.video) s.setSpeaker(true)
                callId = ringing.callId
                val answerSdp = runCatching { s.createAnswer(ringing.offerSdp) }
                    .getOrElse {
                        chat.skein.ClientLog.sink("SkeinCall", "answer failed: ${it::class.simpleName}: ${it.message}")
                        return@withLock endInternal(failed = true)
                    }
                applyBufferedRemoteIce()
                runCatching { api.answerCall(ringing.callId, answerSdp) }
                    .onFailure { return@withLock collapse(it) }
                _state.value = CallState.Active(ringing.callId, ringing.cid, ringing.callerName, clock.nowMillis(), ringing.video)
                flushLocalIce()
            }
        }
    }

    fun decline() {
        scope.launch {
            mutex.withLock {
                val ringing = _state.value as? CallState.IncomingRinging ?: return@withLock
                runCatching { api.declineCall(ringing.callId) }
                teardown("declined")
            }
        }
    }

    fun end() {
        scope.launch { mutex.withLock { endInternal(failed = false) } }
    }

    fun setMuted(muted: Boolean) = session?.setMuted(muted) ?: Unit

    fun setSpeaker(on: Boolean) = session?.setSpeaker(on) ?: Unit

    fun setCameraEnabled(on: Boolean) = session?.setCameraEnabled(on) ?: Unit

    fun switchCamera() = session?.switchCamera() ?: Unit

    /** The Ended surface was seen; return to idle so the next call can exist. */
    fun acknowledgeEnded() {
        if (_state.value is CallState.Ended) _state.value = CallState.Idle
    }

    private suspend fun onFrame(frame: SocketEvent) {
        val account = me() ?: return
        if (locked() && (_state.value is CallState.Idle || _state.value is CallState.Ended)) return
        val transition = CallMachine.onFrame(_state.value, account, frame, clock.nowMillis())
        _state.value = transition.state
        for (effect in transition.effects) {
            when (effect) {
                is CallEffect.ApplyAnswer -> {
                    runCatching { session?.applyAnswer(effect.sdp) }.onFailure { endInternal(failed = true) }
                    applyBufferedRemoteIce()
                }

                is CallEffect.AddIce -> {
                    val s = session
                    if (s == null) {
                        pendingRemoteIce += effect.candidate
                    } else {
                        runCatching { s.addRemoteIce(effect.candidate) }
                    }
                }

                is CallEffect.Teardown -> closeMedia()

                CallEffect.StopRingingElsewhere -> closeMedia()
            }
        }
    }

    /**
     * The ICE half of setting a call up: fetch the credentials, then let [RelayPolicy] decide
     * what may be done with them. The setting is read here — once per `place`/`answer`, at
     * setup — so a toggle applies to the next call and never to one in progress.
     */
    private suspend fun icePlan(): RelayPolicy.Plan {
        // Read BEFORE the fetch, not after it. The setting is read at call setup and never
        // affects a call in progress, and `turnCredentials()` can hang for the whole 30 s
        // request timeout -- long enough for the user to open Settings and flip it. Reading it
        // afterwards applies that flip to the call already ringing, in the fail-open
        // direction: a call answered under protection would go direct.
        val on = relayOnly()
        val fetched = runCatching {
            val turn = api.turnCredentials()
            CallMediaPlatform.IceConfig(turn.username, turn.credential, turn.uris)
        }.getOrNull()
        return RelayPolicy.plan(on, fetched)
    }

    /**
     * The forced relay could not be had, so no peer connection is opened and no candidate of
     * any kind is gathered. Terminal and local — the surface renders the reason and
     * acknowledges itself.
     *
     * No verb is sent. On the place path nothing was placed, so the server has nothing to end;
     * on the answer path the ring expires by the server's own timeout, exactly as it already
     * does when `createAnswer` fails on this device — and a `decline` here would tell the
     * caller a lie about what happened.
     */
    private fun relayUnavailable(id: Long?) {
        chat.skein.ClientLog.sink("SkeinCall", "relay required but unavailable; no peer connection opened")
        closeMedia()
        _state.value = CallState.Ended(id ?: 0L, RelayPolicy.UNAVAILABLE_REASON)
    }

    private fun openSession(ice: CallMediaPlatform.IceConfig, video: Boolean): CallMediaPlatform.Session? = runCatching {
        media.open(
            ice = ice,
            video = video,
            onLocalIce = { candidate -> scope.launch { mutex.withLock { relayLocalIce(candidate) } } },
            onMediaFailed = { scope.launch { mutex.withLock { endInternal(failed = true) } } },
        )
    }.onFailure {
        chat.skein.ClientLog.sink("SkeinCall", "media open failed: ${it::class.simpleName}: ${it.message}")
    }.getOrNull().also { session = it }

    private suspend fun relayLocalIce(candidate: String) {
        val id = callId
        if (id == null) {
            pendingLocalIce += candidate
        } else {
            runCatching { api.relayIce(id, candidate) }
        }
    }

    private suspend fun flushLocalIce() {
        val id = callId ?: return
        val toSend = pendingLocalIce.toList()
        pendingLocalIce.clear()
        toSend.forEach { runCatching { api.relayIce(id, it) } }
    }

    private suspend fun applyBufferedRemoteIce() {
        val s = session ?: return
        val toApply = pendingRemoteIce.toList()
        pendingRemoteIce.clear()
        toApply.forEach { runCatching { s.addRemoteIce(it) } }
    }

    private suspend fun endInternal(failed: Boolean) {
        val id = callId
        val wasActive = _state.value is CallState.Active
        val wasOutgoing = _state.value is CallState.OutgoingRinging
        if (id != null && (wasActive || wasOutgoing)) {
            runCatching { api.endCall(id, failed = failed && wasActive) }.onFailure {
                collapse(it)
                return
            }
        }
        teardown(
            when {
                failed -> "failed"
                wasOutgoing -> "cancelled"
                else -> "completed"
            },
        )
    }

    /** A verb 409'd: adopt the server's truth. */
    private fun collapse(error: Throwable) {
        val api = error as? SkeinApiException ?: return teardown("failed")
        val serverState = api.apiError.fields?.get("state")?.firstOrNull()
        val serverReason = api.apiError.fields?.get("reason")?.firstOrNull()
        val transition = CallMachine.onConflict(_state.value, serverState, serverReason)
        _state.value = transition.state
        closeMedia()
    }

    private fun teardown(reason: String) {
        val id = callId
        closeMedia()
        _state.value = if (id == null) CallState.Idle else CallState.Ended(id, reason)
    }

    private fun closeMedia() {
        session?.close()
        session = null
        // callId survives into Ended (the surface renders it) and is overwritten by the next
        // place()/answer(); the buffers never outlive the session they were for.
        pendingLocalIce.clear()
        pendingRemoteIce.clear()
    }
}
