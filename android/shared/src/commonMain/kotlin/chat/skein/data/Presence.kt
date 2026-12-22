package chat.skein.data

/**
 * What this device knows about another user's presence, right now.
 *
 * Three states, and one of them is the refusal. [Unavailable] is what the server answers for a
 * hidden target, a reciprocally blinded requester, a block in either direction, a stranger, a
 * user id naming nobody, and a device never seen — six causes producing one value, because the
 * server's statement is an aggregate with no `GROUP BY` and `MAX` over the empty set is `NULL`.
 * There is nothing here for the client to distinguish and nothing it may try to: presence must
 * never become a means of detecting a block.
 */
sealed interface Presence {
    /** Not answered, and deliberately not *why*. */
    data object Unavailable : Presence

    /**
     * Seen recently enough to be treated as reachable — the same threshold the fan-out uses to
     * decide push-versus-socket, which is `liveness_multiplier × heartbeat_interval` on the
     * server and is never re-derived here. It carries no instant: an online answer that also
     * named a moment would restore the precision the minute-flooring exists to remove.
     */
    data object Online : Presence

    /**
     * Epoch millis, already floored to the minute by the server. The client neither rounds it
     * further nor tries to recover what was removed.
     */
    data class LastSeen(val at: Long) : Presence

    companion object {
        const val STATE_ONLINE = "online"
        const val STATE_LAST_SEEN = "last_seen"
        const val STATE_UNAVAILABLE = "unavailable"

        /** The wire's three bodies, decoded — and anything else becomes [Unavailable]. */
        fun fromWire(state: String?, lastSeenAtIso: String?): Presence = when (state) {
            STATE_ONLINE -> Online
            STATE_LAST_SEEN -> Timestamps.parseMillis(lastSeenAtIso)?.let(::LastSeen) ?: Unavailable
            else -> Unavailable
        }
    }
}

/**
 * The two values of `presence_visibility`, which is the whole domain — a third would be a
 * server migration and a conversation rather than a string somebody adds on a Friday.
 */
object PresenceVisibility {
    const val EVERYONE = "everyone"
    const val NOBODY = "nobody"
}
