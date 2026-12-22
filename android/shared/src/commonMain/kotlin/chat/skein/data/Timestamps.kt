package chat.skein.data

import kotlin.time.Instant

/** Every stored timestamp is epoch-millis `INTEGER`, never a formatted string. */
object Timestamps {
    fun parseMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return runCatching { Instant.parse(iso).toEpochMilliseconds() }.getOrElse {
            // Tolerate a bare epoch-millis or epoch-seconds number rather than failing a whole
            // sync batch over one malformed field.
            iso.toLongOrNull()?.let { n -> if (n < 100_000_000_000L) n * 1000 else n }
                ?: run {
                    chat.skein.ClientLog.sink("Timestamps", "unparseable timestamp dropped: ${iso.take(40)}")
                    null
                }
        }
    }

    fun parseMillisOr(iso: String?, fallback: Long): Long = parseMillis(iso) ?: fallback

    fun formatIso(millis: Long): String = Instant.fromEpochMilliseconds(millis).toString()
}
