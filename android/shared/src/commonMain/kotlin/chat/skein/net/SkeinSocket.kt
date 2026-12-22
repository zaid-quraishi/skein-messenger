package chat.skein.net

import chat.skein.ClientLog
import chat.skein.data.SessionStore
import chat.skein.debug.InjectedSocketFailure
import chat.skein.debug.NetworkFaults
import chat.skein.outbox.Backoff
import chat.skein.platform.Clock
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The Pusher protocol implemented over a Ktor `WebSocketSession` rather than
 * `pusher-websocket-java`, which would pin the socket layer to Android.
 *
 * Receive-only. Nothing is ever published from this class; every client→server call is REST.
 */
class SkeinSocket(
    private val scope: CoroutineScope,
    private val client: HttpClient,
    private val api: SkeinApi,
    private val endpoints: SkeinEndpoints,
    private val session: SessionStore,
    private val clock: Clock,
    /**
     * The `401` handler: the same route [chat.skein.sync.SyncEngine]'s own `onUnauthenticated`
     * takes for its two REST calls, so a channel-authorisation `401` ends the session and
     * routes to `Route.Auth` instead of spinning the reconnect loop forever re-authenticating a
     * credential the server has already revoked.
     */
    private val onUnauthenticated: suspend () -> Unit = {},
) {
    private val _state = MutableStateFlow(SocketState.Disconnected)
    val state: StateFlow<SocketState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<SocketEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<SocketEvent> = _events.asSharedFlow()

    private var job: Job? = null
    private var attempt = 0

    /**
     * Whether the app currently *wants* a socket at all, as opposed to whether one happens to
     * be up. Consulted only by [reconnectNow], so a network trigger cannot resurrect a
     * connection the app deliberately dropped when it went to the background or one the loop
     * abandoned as fatal.
     */
    private var wanted = false

    /**
     * Whether the app currently wants a socket — read by the app-lock tests to assert a locked
     * or decoy state holds none, where [state] alone races the reconnect loop.
     */
    internal val wantedNow: Boolean get() = wanted

    /**
     * One decoded frame onto [events], exactly where the connection loop puts one — for the
     * app-lock tests that count how many times a single frame is applied.
     */
    internal suspend fun deliver(event: SocketEvent) = _events.emit(event)

    /**
     * [deliver]'s twin for the connection state: a test stands in for a session the fake
     * engine cannot open, where a real socket would have reached [state] by its frames.
     */
    internal fun enterStateForTest(state: SocketState) {
        _state.value = state
    }

    fun connect() {
        wanted = true
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                // Wrapped so an uncaught throw cannot silently stop the reconnect loop.
                val fatal = runCatching { runSession() }.getOrElse { t ->
                    if (t is CancellationException) throw t
                    /*
                     * Retrying forever is right; doing it silently is not. Without this line a
                     * socket that can never connect is invisible — the loop just spins, and
                     * the only symptom is that live events never arrive.
                     */
                    ClientLog.sink("SkeinSocket", "session failed: ${t::class.simpleName}: ${t.message}")
                    false
                }
                publish(SocketState.Disconnected)
                if (fatal) {
                    wanted = false
                    return@launch
                }
                attempt += 1
                delay(Backoff.Socket.delayFor(attempt).inWholeMilliseconds)
            }
        }
    }

    /** A session's own state write. */
    private suspend fun publish(state: SocketState) {
        currentCoroutineContext().ensureActive()
        _state.value = state
    }

    fun disconnect() {
        wanted = false
        job?.cancel()
        job = null
        _state.value = SocketState.Disconnected
    }

    /** The validated-network trigger. */
    fun reconnectNow() {
        if (!wanted || _state.value == SocketState.Subscribed) return
        job?.cancel()
        job = null
        attempt = 0
        connect()
    }

    /** The default network went away. */
    fun onNetworkLost() {
        if (!wanted) return
        job?.cancel()
        job = null
        _state.value = SocketState.Disconnected
        attempt = 0
        connect()
    }

    /** @return true when the failure is fatal and reconnecting is pointless. */
    private suspend fun runSession(): Boolean {
        val current = session.peek()
        if (current == null) {
            /* Returning fatal=true here stops the reconnect loop permanently. */
            ClientLog.sink("SkeinSocket", "no session; not connecting")
            return true
        }
        /*
         * Connecting covers the DISCOVERY too, and is set before it rather than after. Nothing
         * renders differently today — `ViewModels.threadState` collapses Connecting and
         * Disconnected into the same weaving thread — so this is about the state being true
         * rather than about a visible bug: with the assignment below the fetch, `state` said
         * Disconnected through a round trip this object had already begun, and both readers of
         * it ([reconnectNow] and the header) would be reasoning from that.
         */
        publish(SocketState.Connecting)
        val resolved = endpoints.withSocketFrom(discoverEndpoint())
        val origin = resolved.socketOrigin
        ClientLog.sink("SkeinSocket", "connecting url=$origin key=${resolved.appKey}")
        var fatal = false
        val path = "/app/${resolved.appKey}?protocol=7&client=skein-android&version=1"
        val url = "$origin$path"

        client.webSocket(url) {
            var socketId: String? = null
            var activityTimeoutMs = DEFAULT_ACTIVITY_TIMEOUT_MS
            var connectedAt = 0L
            var silenceLimit = silenceLimitMs(activityTimeoutMs)

            while (true) {
                val text = nextText(silenceLimit) ?: return@webSocket
                // `DROP_IN` fault injection: swallow this frame before it is even parsed —
                // indistinguishable from a real dropped packet.
                if (NetworkFaults.consumeInboundDrop()) continue
                val envelope = runCatching { SkeinJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
                when (val event = envelope["event"]?.jsonPrimitive?.contentOrNullSafe()) {
                    "pusher:connection_established" -> {
                        // `data` is a JSON string, double-encoded: decode twice.
                        val data = envelope.innerObject("data") ?: continue
                        socketId = data["socket_id"]?.jsonPrimitive?.contentOrNullSafe()
                        activityTimeoutMs = (data["activity_timeout"]?.jsonPrimitive?.contentOrNullSafe()?.toLongOrNull() ?: 120L) * 1000
                        // Only now is the server's own cadence known; until the handshake the
                        // default deadline above is what guards a socket that connects at TCP
                        // level and then never says anything.
                        silenceLimit = silenceLimitMs(activityTimeoutMs)
                        connectedAt = clock.nowMillis()
                        publish(SocketState.Authenticating)
                        if (!authenticate(socketId, *presenceChannels(current.userId, current.deviceId))) {
                            return@webSocket
                        }
                        startKeepalive(activityTimeoutMs)
                    }

                    "pusher_internal:subscription_succeeded" -> {
                        publish(SocketState.Subscribed)
                        // Reset the attempt counter only after a connection has survived 60
                        // seconds. Resetting on open turns a server that
                        // accepts-then-immediately-drops into a hot reconnect loop that looks
                        // successful every time.
                        scope.launch {
                            delay(STABLE_CONNECTION_MS)
                            if (_state.value == SocketState.Subscribed &&
                                clock.nowMillis() - connectedAt >= STABLE_CONNECTION_MS
                            ) {
                                attempt = 0
                            }
                        }
                    }

                    "pusher:ping" -> sendFrame(SkeinJson.encodeToString(JsonObject.serializer(), pongFrame()))

                    "pusher:pong" -> Unit

                    "pusher:error" -> {
                        fatal = handlePusherError(envelope.innerObject("data"))
                        return@webSocket
                    }

                    null -> Unit

                    else -> dispatch(event, envelope)
                }
            }
        }
        return fatal
    }

    private suspend fun discoverEndpoint(): RuntimeConfig? = withTimeoutOrNull(CONFIG_TIMEOUT_MS) {
        runCatching { api.runtimeConfig() }.getOrElse { t ->
            if (t is CancellationException) throw t
            ClientLog.sink("SkeinSocket", "config unavailable (${t::class.simpleName}); using built-in endpoint")
            null
        }
    }

    /**
     * Pulled out of [runSession]'s frame loop to keep that function's cyclomatic
     * complexity under the detekt threshold. `attempt` is reset here (4200–4299 codes,
     * "reconnect immediately") rather than left to the caller.
     *
     * @return true for a fatal error (4000–4099, e.g. a bad app key) that must not loop;
     *  false for anything else, including the unrecognised-code case (4100–4199 and
     *  beyond reconnect after backoff, same as a fatal=false plain disconnect).
     */
    private fun handlePusherError(data: JsonObject?): Boolean {
        val code = data?.get("code")?.jsonPrimitive?.contentOrNullSafe()?.toIntOrNull()
        when (code) {
            in FATAL_RANGE -> return true
            in IMMEDIATE_RANGE -> attempt = 0
            else -> Unit
        }
        return false
    }

    /**
     * The next text frame, under a read deadline — the whole airplane-mode fix.
     *
     * Losing the interface tears the TCP connection down with neither FIN nor RST, so the
     * socket is half-dead rather than closed: no close frame ever arrives, so a plain `for
     * (frame in incoming)` blocks forever, and the keepalive's `pusher:ping` writes keep
     * succeeding because they only reach the kernel send buffer — `send` cannot throw until TCP
     * retransmission gives up, 15+ minutes later.
     *
     * @return null when the session is over, having already logged why.
     */
    private suspend fun DefaultClientWebSocketSession.nextText(silenceLimitMs: Long): String? {
        while (true) {
            val received = receiveWithin(incoming, silenceLimitMs)
            if (received == null) {
                ClientLog.sink("SkeinSocket", "read deadline: no inbound frame in ${silenceLimitMs}ms; dropping half-dead session")
                return null
            }
            val frame = received.getOrNull()
            if (frame == null) {
                // The `for (frame in incoming)` form ended here in silence, which reads
                // exactly like a socket that was never connected in the first place.
                ClientLog.sink("SkeinSocket", "closed by peer: ${received.exceptionOrNull()?.message ?: "no reason given"}")
                return null
            }
            val text = (frame as? Frame.Text)?.readText()
            if (text != null) return text
        }
    }

    /**
     * Subscribe to both private channels, treating ANY shortfall as session-fatal.
     *
     * The predecessor authorised each channel under a `runCatching { }.getOrNull() ?: return` —
     * one failed REST call silently abandoned the subscription while leaving the session OPEN.
     */
    private suspend fun DefaultClientWebSocketSession.authenticate(socketId: String?, vararg channels: String): Boolean {
        watchSubscribeDeadline()
        val id = socketId ?: run {
            ClientLog.sink("SkeinSocket", "connection_established without socket_id; ending session to retry")
            return false
        }
        for (channel in channels) {
            if (!subscribe(id, channel)) return false
        }
        return true
    }

    private fun DefaultClientWebSocketSession.watchSubscribeDeadline() {
        launch {
            delay(SUBSCRIBE_TIMEOUT_MS)
            if (_state.value != SocketState.Subscribed) {
                ClientLog.sink("SkeinSocket", "not subscribed within ${SUBSCRIBE_TIMEOUT_MS}ms; closing to retry")
                close(CloseReason(CloseReason.Codes.NORMAL, "subscribe deadline"))
            }
        }
    }

    internal suspend fun authoriseOrEndSession(socketId: String, channel: String): BroadcastAuthResponse? =
        runCatching { api.authoriseChannel(socketId, channel) }
            .onFailure {
                if (it is CancellationException) throw it
                if (it is SkeinApiException && it.status == 401) {
                    ClientLog.sink("SkeinSocket", "authorise failed for $channel: 401, ending session")
                    session.clear()
                    onUnauthenticated()
                } else {
                    // The one line separating "authorisation is failing" from a socket that
                    // looks connected and receives nothing — see authenticate's header.
                    ClientLog.sink("SkeinSocket", "authorise failed for $channel: ${it::class.simpleName}: ${it.message}")
                }
            }
            .getOrNull()

    private suspend fun DefaultClientWebSocketSession.subscribe(socketId: String, channel: String): Boolean {
        val auth = authoriseOrEndSession(socketId, channel) ?: return false
        sendFrame(SkeinJson.encodeToString(JsonObject.serializer(), subscribeFrame(channel, auth)))
        return true
    }

    private fun DefaultClientWebSocketSession.startKeepalive(activityTimeoutMs: Long) {
        launch {
            while (isActive) {
                delay(activityTimeoutMs / 2)
                runCatching { sendFrame(SkeinJson.encodeToString(JsonObject.serializer(), pingFrame())) }
                    .onFailure { return@launch }
            }
        }
    }

    private suspend fun DefaultClientWebSocketSession.sendFrame(text: String) {
        if (NetworkFaults.consumeOutboundFailure()) throw InjectedSocketFailure()
        send(text)
    }

    /**
     * Received-frame tolerance: discard — without partial application and without closing the
     * connection — any frame that fails to parse, omits a required field, carries an
     * unsupported `v`, or carries a `t` outside the known vocabulary. Anything a discarded
     * frame carried is recovered by the next delta sync.
     */
    private suspend fun dispatch(pusherEvent: String, frame: JsonObject) {
        if (pusherEvent !in FrameType.KNOWN) return
        val payload = frame.innerObject("data") ?: return
        val envelope = runCatching { SkeinJson.decodeFromJsonElement(Envelope.serializer(), payload) }.getOrNull() ?: return
        if (!envelope.isSupportedVersion) return
        val d = envelope.d as? JsonObject ?: return
        val cid = envelope.cid ?: d["conversation_id"]?.jsonPrimitive?.contentOrNullSafe()
        _events.emit(decodeFrame(pusherEvent, d, cid) ?: return)
    }

    private fun pingFrame() = buildJsonObject { put("event", JsonPrimitive("pusher:ping")) }

    private fun pongFrame() = buildJsonObject { put("event", JsonPrimitive("pusher:pong")) }

    private companion object {
        const val DEFAULT_ACTIVITY_TIMEOUT_MS = 120_000L
        const val STABLE_CONNECTION_MS = 60_000L

        /**
         * How long a session may sit past connection_established without reaching Subscribed
         * before it is closed and retried.
         */
        const val SUBSCRIBE_TIMEOUT_MS = 30_000L

        /**
         * The `connectTimeoutMillis` of [buildHttpClient]'s `HttpTimeout` block, restated as
         * the deadline for the discovery GET — see [discoverEndpoint] for why it is that
         * number and not the 30 s `requestTimeoutMillis` the call would otherwise inherit.
         */
        const val CONFIG_TIMEOUT_MS = 15_000L
        val FATAL_RANGE = 4000..4099
        val IMMEDIATE_RANGE = 4200..4299
    }
}

/** The two channels every connection subscribes to. */
internal fun presenceChannels(userId: String, deviceId: String): Array<String> =
    arrayOf("private-user.$userId", "presence-device.$deviceId")

/**
 * The outbound `pusher:subscribe` frame. Pulled out of [SkeinSocket.subscribe] for the same
 * testability reason as [presenceChannels]: it touches no socket, so a jvmTest can build one
 * directly off a [BroadcastAuthResponse] and read the JSON back.
 */
internal fun subscribeFrame(channel: String, auth: BroadcastAuthResponse): JsonObject = buildJsonObject {
    put("event", JsonPrimitive("pusher:subscribe"))
    put(
        "data",
        buildJsonObject {
            put("channel", JsonPrimitive(channel))
            put("auth", JsonPrimitive(auth.auth))
            auth.channelData?.let { put("channel_data", JsonPrimitive(it)) }
        },
    )
}

/**
 * The frame vocabulary's decoder, pulled out of [SkeinSocket.dispatch] for the reason
 * [receiveWithin] was: a Ktor `WebSocketSession` cannot be faked without an embedded server,
 * so this is the seam a unit test drives the real decode through. It is also where every `?:
 * return` that discards a malformed frame lives, which is the behaviour worth pinning —
 * [chat.skein.sync.ReactionFrameTest] does exactly that for `reaction.update`.
 *
 * @return null for any frame that must be discarded: a missing required field, an
 *  unrecognised type, or — for the one frame carrying an array — a payload the serializer
 *  rejects. Never a partially-populated event; discarding is whole or not at all, and
 *  whatever the frame carried is recovered by the next delta.
 */
internal fun decodeFrame(pusherEvent: String, d: JsonObject, cid: String?): SocketEvent? {
    return when (pusherEvent) {
        FrameType.MSG_NEW -> {
            val m = runCatching { SkeinJson.decodeFromJsonElement(WireMessage.serializer(), d) }.getOrNull() ?: return null
            SocketEvent.MsgNew(m.conversationId ?: cid ?: return null, m)
        }

        FrameType.MSG_EDIT -> SocketEvent.MsgEdit(
            conversationId = cid ?: return null,
            messageId = d.str("message_id") ?: return null,
            seq = d.long("seq") ?: return null,
            rev = d.long("rev") ?: return null,
            editedAt = d.str("edited_at"),
            body = d.str("body"),
        )

        FrameType.MSG_DELETE -> SocketEvent.MsgDelete(
            conversationId = cid ?: return null,
            messageId = d.str("message_id") ?: return null,
            seq = d.long("seq") ?: return null,
            rev = d.long("rev") ?: return null,
            deletedAt = d.str("deleted_at"),
        )

        FrameType.READ_UPDATE ->
            SocketEvent.ReadUpdate(cid ?: return null, d.str("user_id") ?: return null, d.long("seq") ?: return null, d.str("at"))

        FrameType.DELIVERED_UPDATE ->
            SocketEvent.DeliveredUpdate(cid ?: return null, d.str("user_id") ?: return null, d.long("seq") ?: return null, d.str("at"))

        // Both integers are always present; a frame missing either is discarded whole rather
        // than half-applied, like every other frame in this dispatcher.
        FrameType.TICKS_UPDATE ->
            SocketEvent.TicksUpdate(cid ?: return null, d.long("read_seq") ?: return null, d.long("delivered_seq") ?: return null)

        FrameType.CONV_CHANGED -> SocketEvent.ConvChanged(cid ?: return null)

        FrameType.REACTION_UPDATE -> SocketEvent.ReactionUpdate(
            conversationId = cid ?: return null,
            messageId = d.str("message_id") ?: return null,
            rev = d.long("rev") ?: return null,
            reactions = runCatching {
                SkeinJson.decodeFromJsonElement(ListSerializer(WireReaction.serializer()), d["reactions"] ?: return null)
            }.getOrNull() ?: return null,
        )

        // Discard-whole on a malformed payload, like every frame here: what it carried comes
        // back on the next delta, because the vote that produced it advanced the message's
        // `rev`.
        FrameType.POLL_UPDATE -> SocketEvent.PollUpdate(
            conversationId = cid ?: return null,
            messageId = d.str("message_id") ?: return null,
            rev = d.long("rev") ?: return null,
            poll = runCatching {
                SkeinJson.decodeFromJsonElement(WirePoll.serializer(), d["poll"] ?: return null)
            }.getOrNull() ?: return null,
        )

        // `pinned` may be a legitimate null (an unpin), so unlike its siblings the arm decodes
        // it leniently rather than discarding the frame when the key is null.
        FrameType.PIN_UPDATE -> SocketEvent.PinUpdate(
            conversationId = cid ?: return null,
            messageId = d.str("message_id") ?: return null,
            rev = d.long("rev") ?: return null,
            pin = d["pinned"]?.let { element ->
                runCatching { SkeinJson.decodeFromJsonElement(WirePin.serializer(), element) }.getOrNull()
            },
        )

        FrameType.TYPING -> SocketEvent.Typing(cid ?: return null, d.str("user_id") ?: return null, d.bool("on") ?: true)

        FrameType.CONN_CLOSE -> SocketEvent.ConnClose(d.str("reason"))

        FrameType.CALL_OFFER -> {
            val caller = d["caller"] as? JsonObject ?: return null
            SocketEvent.CallOffer(
                conversationId = cid ?: return null,
                callId = d.long("call_id") ?: return null,
                callerUserId = caller.str("user_id") ?: return null,
                callerName = caller.str("display_name") ?: "",
                sdp = d.str("sdp") ?: return null,
                kind = d.str("kind") ?: "voice",
            )
        }

        FrameType.CALL_ANSWER -> SocketEvent.CallAnswer(
            conversationId = cid ?: return null,
            callId = d.long("call_id") ?: return null,
            sdp = d.str("sdp") ?: return null,
            answeredBy = d.str("answered_by") ?: return null,
        )

        FrameType.CALL_ICE -> SocketEvent.CallIce(
            conversationId = cid ?: return null,
            callId = d.long("call_id") ?: return null,
            candidate = d.str("candidate") ?: return null,
            fromUserId = d.str("from") ?: return null,
        )

        FrameType.CALL_END -> SocketEvent.CallEnd(
            conversationId = cid ?: return null,
            callId = d.long("call_id") ?: return null,
            reason = d.str("reason") ?: return null,
        )

        else -> null
    }
}

// --- the read deadline --------------------------------------------------------

/** The Pusher-client convention: a server still on the other end answers within 30 s. */
internal const val PONG_TIMEOUT_MS = 30_000L

/**
 * How long inbound silence is tolerated before the connection is presumed half-dead.
 *
 * The keepalive pings every `activityTimeoutMs / 2`, so a server that is still reachable has
 * to put *something* on the wire inside that window plus the pong grace.
 */
internal fun silenceLimitMs(activityTimeoutMs: Long): Long = activityTimeoutMs / 2 + PONG_TIMEOUT_MS

/**
 * Named, rather than inlined into the frame loop, for exactly one reason: a Ktor
 * `WebSocketSession` cannot be faked without an embedded server, so this is the seam a unit
 * test drives the real deadline through against a plain `Channel<Frame>`.
 *
 * @return null when the deadline expired with nothing received; otherwise the channel's own
 *  result, which distinguishes a frame from a peer that hung up.
 */
internal suspend fun receiveWithin(incoming: ReceiveChannel<Frame>, limitMs: Long): ChannelResult<Frame>? =
    withTimeoutOrNull(limitMs) { incoming.receiveCatching() }

// --- tolerant accessors -------------------------------------------------------

private fun JsonPrimitive.contentOrNullSafe(): String? = runCatching { content }.getOrNull()

/** Pusher double-encodes `data` as a JSON string; tolerate both forms. */
private fun JsonObject.innerObject(key: String): JsonObject? {
    val raw = this[key] ?: return null
    (raw as? JsonObject)?.let { return it }
    val text = (raw as? JsonPrimitive)?.contentOrNullSafe() ?: return null
    return runCatching { SkeinJson.parseToJsonElement(text).jsonObject }.getOrNull()
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNullSafe()

private fun JsonObject.long(key: String): Long? = str(key)?.toLongOrNull()

private fun JsonObject.bool(key: String): Boolean? = str(key)?.lowercase()?.let { it == "true" || it == "1" }
