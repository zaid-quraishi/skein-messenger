package chat.skein.call

import chat.skein.net.SocketEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The seam between the socket and whoever is running a call. Mirrors `TypingBus`: call frames
 * are ephemeral, land in no table, and are re-emitted for the call controller to fold through
 * [CallMachine].
 *
 * Replay is deliberately 0: a frame nobody collects is dropped. The Android layer therefore
 * subscribes at APP scope (not screen scope) so an incoming offer always has a collector; a
 * subscriber arriving late does not want a stale offer replayed at it — the server's 45 s
 * referee has usually already spoken, and the truth is one REST read away.
 */
class CallBus {
    private val _frames = MutableSharedFlow<SocketEvent>(extraBufferCapacity = 16)
    val frames: SharedFlow<SocketEvent> = _frames

    /**
     * How many collectors are listening. With replay 0 an offer emitted before the controller
     * subscribes is simply lost, so a test that asserts an offer was IGNORED must first see a
     * subscriber here, or it proves nothing.
     */
    internal val subscribers: StateFlow<Int> get() = _frames.subscriptionCount

    suspend fun emit(event: SocketEvent) {
        _frames.emit(event)
    }
}
