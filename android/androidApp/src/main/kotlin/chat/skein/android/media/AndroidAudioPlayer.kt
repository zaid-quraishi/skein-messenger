package chat.skein.android.media

import android.media.MediaPlayer
import chat.skein.platform.AudioPlayback
import chat.skein.platform.AudioPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The in-bubble voice player. */
class AndroidAudioPlayer : AudioPlayer {

    private val _playback = MutableStateFlow<AudioPlayback?>(null)
    override val playback: StateFlow<AudioPlayback?> = _playback.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob())
    private var player: MediaPlayer? = null
    private var ticker: Job? = null

    override suspend fun toggle(path: String) {
        val current = player
        if (current != null && _playback.value?.path == path) {
            if (current.isPlaying) pause(current, path) else resume(current, path)
            return
        }
        stop()
        val started = runCatching {
            MediaPlayer().apply {
                setDataSource(path)
                prepare()
                // Rewind and publish a stopped state rather than leaving the bar full: a voice
                // note the user has heard should be replayable with one more tap, and a
                // 100%-filled track that does nothing on tap reads as broken.
                setOnCompletionListener {
                    seekTo(0)
                    _playback.value = AudioPlayback(path, 0, duration.toLong().coerceAtLeast(0), playing = false)
                    ticker?.cancel()
                }
                start()
            }
        }.getOrNull() ?: return
        player = started
        _playback.value = AudioPlayback(path, 0, started.duration.toLong().coerceAtLeast(0), playing = true)
        tick(started, path)
    }

    override fun stop() {
        ticker?.cancel()
        ticker = null
        player?.runCatching { release() }
        player = null
        _playback.value = null
    }

    private fun pause(current: MediaPlayer, path: String) {
        current.pause()
        ticker?.cancel()
        _playback.value = snapshot(current, path, playing = false)
    }

    private fun resume(current: MediaPlayer, path: String) {
        current.start()
        _playback.value = snapshot(current, path, playing = true)
        tick(current, path)
    }

    private fun tick(current: MediaPlayer, path: String) {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                // The player is released on `stop`, and a released MediaPlayer throws on every
                // accessor; the guard keeps a race between stop() and this loop from taking
                // the scope's next launch with it.
                if (player !== current) return@launch
                if (!runCatching { current.isPlaying }.getOrDefault(false)) return@launch
                _playback.value = snapshot(current, path, playing = true)
            }
        }
    }

    private fun snapshot(current: MediaPlayer, path: String, playing: Boolean) = AudioPlayback(
        path = path,
        positionMs = runCatching { current.currentPosition.toLong() }.getOrDefault(0L).coerceAtLeast(0L),
        durationMs = runCatching { current.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L),
        playing = playing,
    )

    private companion object {
        /**
         * Fast enough that a progress track moves smoothly, slow enough that a paused screen
         * costs nothing — the ticker is cancelled outright when not playing.
         */
        const val TICK_MS = 200L
    }
}
