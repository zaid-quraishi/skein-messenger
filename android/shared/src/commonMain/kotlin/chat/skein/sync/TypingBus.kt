package chat.skein.sync

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class TypingSignal(val conversationId: String, val userId: String, val on: Boolean, val at: Long)

/**
 * Typing is ephemeral and never persisted anywhere. It is the one server→client signal that
 * does not become a row.
 */
class TypingBus {
    private val _signals = MutableSharedFlow<TypingSignal>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val signals: SharedFlow<TypingSignal> = _signals.asSharedFlow()

    fun emit(signal: TypingSignal) {
        _signals.tryEmit(signal)
    }
}
