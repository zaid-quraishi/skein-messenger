package chat.skein.media

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable

/**
 * What [copyCapped] copied.
 *
 * There is no third, "cancelled" case: a coroutine cancellation propagates out of [copyCapped]
 * exactly as it does out of any other suspend function — through the exception channel, not a
 * return value — so the caller's own `finally` is what deletes a partial file on that path,
 * the same block that handles [OverCap].
 */
sealed interface CappedCopy {
    /**
     * [bytes] reached [copyCapped]'s cap or stayed under it; every byte [source] had was
     * written to [sink].
     */
    data class Complete(val bytes: Long) : CappedCopy

    /**
     * [bytes] is where the copy stopped: between `cap + 1` and `cap` plus one chunk, since it
     * stops at the first chunk that goes over. Never the source's size. [copyCapped] does not
     * delete anything — it only ever knows [sink] as a channel — the caller owns that, in the
     * same `finally` a cancellation reaches.
     */
    data class OverCap(val bytes: Long) : CappedCopy
}

/** The byte count either case carries, without a `when` at every call site. */
fun CappedCopy.bytes(): Long = when (this) {
    is CappedCopy.Complete -> bytes
    is CappedCopy.OverCap -> bytes
}

private const val COPY_CHUNK_BYTES = 8192

/**
 * Streams [source] into [write] a chunk at a time, stopping the instant more than [cap] bytes
 * have been written: a keyboard's clipboard chip can offer a 200 MB image, and this is what
 * keeps it from being buffered — or even fully written to disk — on its way to being refused.
 * Read once by every passthrough insert and once by
 * [chat.skein.platform.MediaPlatform.pickImage]'s `passthrough` branch and `pickDocument`, so
 * the cap is enforced in exactly one place.
 */
suspend fun copyCapped(source: ByteReadChannel, cap: Long, write: suspend (buffer: ByteArray, length: Int) -> Unit): CappedCopy {
    val buffer = ByteArray(COPY_CHUNK_BYTES)
    var total = 0L
    while (true) {
        val read = source.readAvailable(buffer, 0, buffer.size)
        if (read == -1) break
        if (read > 0) {
            write(buffer, read)
            total += read
            if (total > cap) return CappedCopy.OverCap(total)
        }
    }
    return CappedCopy.Complete(total)
}
