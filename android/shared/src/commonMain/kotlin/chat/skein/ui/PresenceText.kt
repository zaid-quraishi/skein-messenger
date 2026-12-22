package chat.skein.ui

/**
 * The typing indicator's local timeout.
 *
 * 2.5 × [TYPING_REFRESH_MS], so two consecutive refreshes lost to a network flap still do not
 * clear an indicator that is genuinely live, while a peer who force-quits mid-compose stops
 * being reported as typing within fifteen seconds instead of never.
 */
internal const val TYPING_TIMEOUT_MS = 15_000L

/**
 * How often a non-empty composer re-posts `typing`.
 *
 * The server allows 30 of these a minute per user, across every conversation. Six seconds is
 * ten a minute from one composer, which leaves room for a second device.
 */
internal const val TYPING_REFRESH_MS = 6_000L

/**
 * Milliseconds of life left in a typing signal stamped at [at] and considered at [now]; zero or
 * less means it has already expired and the indicator clears immediately.
 */
internal fun typingRemainingMs(at: Long, now: Long): Long = TYPING_TIMEOUT_MS - (now - at)
