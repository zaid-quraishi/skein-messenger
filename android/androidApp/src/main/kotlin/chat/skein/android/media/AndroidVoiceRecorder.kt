package chat.skein.android.media

import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import chat.skein.platform.MicrophoneRefused
import chat.skein.platform.VoiceRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * `MediaRecorder`, branching on the API level exactly once.
 *
 * ```
 * API >= 29   OutputFormat.OGG     AudioEncoder.OPUS   audio/ogg   48 kHz  32 kbps
 * API 24-28   OutputFormat.MPEG_4  AudioEncoder.AAC    audio/mp4   44.1 kHz 64 kbps
 *
 * ```
 */
class AndroidVoiceRecorder(private val pickers: ActivityMediaPickers) : VoiceRecorder {

    override val mime: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) OGG else MP4

    private var recorder: MediaRecorder? = null
    private var path: String? = null

    /**
     * Prompts for `RECORD_AUDIO` if it is not held, then starts.
     *
     * Throws rather than failing quietly: [chat.skein.media.MediaStaging.startVoice] turns
     * this into a null so the composer can put the microphone button back, and a recorder that
     * returned normally without recording would produce a zero-length note the user believed
     * in.
     */
    override suspend fun start(path: String) {
        check(recorder == null) { "a recording is already in progress" }
        if (!pickers.ensureAudioPermission()) throw MicrophoneRefused()

        withContext(Dispatchers.IO) {
            File(path).parentFile?.mkdirs()
            // The no-argument constructor is deprecated at API 31 in favour of
            // MediaRecorder(Context) and still fully functional.
            @Suppress("DEPRECATION")
            val recorder = MediaRecorder()
            runCatching {
                recorder.configure(path)
                recorder.prepare()
                recorder.start()
            }.onFailure { error ->
                runCatching { recorder.release() }
                throw error
            }
            this@AndroidVoiceRecorder.recorder = recorder
            this@AndroidVoiceRecorder.path = path
        }
    }

    override suspend fun stop(): Long? = withContext(Dispatchers.IO) {
        val recorder = this@AndroidVoiceRecorder.recorder ?: return@withContext null
        val path = this@AndroidVoiceRecorder.path
        this@AndroidVoiceRecorder.recorder = null
        this@AndroidVoiceRecorder.path = null

        // `stop()` throws IllegalStateException when the recorder has already stopped itself
        // at the five-minute cap, and when it is stopped before it captured a single frame.
        // Both leave the finalised (or absent) file as the source of truth, which is what is
        // read below either way.
        runCatching { recorder.stop() }.onFailure { Log.i(TAG, "recorder already stopped: ${it.message}") }
        runCatching { recorder.release() }

        path?.let { MediaEncoder.durationOf(it) }
    }

    /**
     * Stops the recording into [path] if it is the one running, and deletes the file. A start
     * the caller abandoned ran `prepare()` and `start()` to the end on the IO thread, which a
     * cancellation cannot interrupt, so it lands here by its path; another screen's recording,
     * into another path, goes on.
     */
    override suspend fun cancel(path: String) {
        withContext(Dispatchers.IO) {
            if (path == this@AndroidVoiceRecorder.path) {
                val recorder = this@AndroidVoiceRecorder.recorder
                this@AndroidVoiceRecorder.recorder = null
                this@AndroidVoiceRecorder.path = null
                recorder?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
            }
            File(path).delete()
        }
    }

    private fun MediaRecorder.configure(path: String) {
        setAudioSource(MediaRecorder.AudioSource.MIC)
        setAudioChannels(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setOutputFormat(MediaRecorder.OutputFormat.OGG)
            setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            setAudioSamplingRate(OPUS_SAMPLE_RATE)
            setAudioEncodingBitRate(OPUS_BITRATE)
        } else {
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioSamplingRate(AAC_SAMPLE_RATE)
            setAudioEncodingBitRate(AAC_BITRATE)
        }
        setMaxDuration(MAX_DURATION_MS)
        setOutputFile(path)
    }

    private companion object {
        const val TAG = "SkeinRecorder"
        const val OGG = "audio/ogg"
        const val MP4 = "audio/mp4"
        const val OPUS_SAMPLE_RATE = 48_000
        const val OPUS_BITRATE = 32_000
        const val AAC_SAMPLE_RATE = 44_100
        const val AAC_BITRATE = 64_000

        /** Five minutes. `config/skein.php`'s `voice_max_ms` is the same number. */
        const val MAX_DURATION_MS = 300_000
    }
}
