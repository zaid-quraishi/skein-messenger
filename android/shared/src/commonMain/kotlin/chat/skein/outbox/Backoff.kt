package chat.skein.outbox

import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * AWS full jitter: `delayFor(attempt) = uniform(0, min(cap, base * factor^(attempt-1)))`.
 *
 * Full jitter, not equal jitter and not none: without it every client that lost its connection
 * to a restarting server retries in lockstep and knocks it over again. Equal jitter trades half
 * that benefit for a smoother worst case no user perceives at a 1 s base.
 */
data class Policy(val base: Duration, val factor: Double, val cap: Duration) {
    fun delayFor(attempt: Int, rng: Random = Random.Default): Duration {
        val n = if (attempt < 1) 1 else attempt
        val ceiling = minOf(cap, base * factor.pow(n - 1))
        return ceiling * rng.nextDouble()
    }
}

object Backoff {
    /**
     * Cap at 60 s, not 5 or 15 minutes. The timer is not the recovery mechanism for a long
     * offline period — the validated-network callback is. The timer is only insurance for when
     * the OS never reports that connectivity returned (VPN transitions, carrier handoffs,
     * captive-portal exits).
     */
    val Outbox = Policy(base = 1.seconds, factor = 2.0, cap = 60.seconds)
    val Socket = Policy(base = 1.seconds, factor = 2.0, cap = 30.seconds)
}
