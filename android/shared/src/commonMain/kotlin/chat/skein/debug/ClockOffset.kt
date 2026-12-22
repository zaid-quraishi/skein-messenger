package chat.skein.debug

import chat.skein.platform.Clock

/**
 * The one process-wide clock skew the `CLOCK_OFFSET` debug broadcast applies, rather than
 * threading an offset parameter through every caller of [Clock] or fighting the platform for
 * permission to change the device's real time.
 *
 * Zero by default and, like [HaltPoints], never imports anything Android — only the debug
 * `BroadcastReceiver` ever calls [set], so this is a permanent no-op in every build that
 * doesn't register it.
 */
object ClockOffset {
    @Volatile
    private var millis: Long = 0L

    fun set(offsetMillis: Long) {
        millis = offsetMillis
    }

    fun get(): Long = millis

    fun apply(realNowMillis: Long): Long = realNowMillis + millis
}

/**
 * Wraps the platform's single injectable time source so every reader of "now" — the outbox,
 * the sync engine, `insertPending`'s `local_created_at` — observes the same skew at once.
 * `seq` is never derived from this clock: it is assigned exclusively by the server's
 * acknowledgement, so no offset applied here can ever reach it.
 */
fun Clock.withDebugOffset(): Clock = Clock { ClockOffset.apply(this.nowMillis()) }
