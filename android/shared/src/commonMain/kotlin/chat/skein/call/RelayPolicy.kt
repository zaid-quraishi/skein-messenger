package chat.skein.call

/** Force relay: the pure decision behind "Protect my IP in calls". */
object RelayPolicy {

    /**
     * The reason a forced-relay call ends with, in [CallState.Ended.reason]. A local word like
     * `failed` and `cancelled`, not one the server ever sends — this call was refused by this
     * device, before any verb reached the server. Named once here because the controller
     * writes it and `CallScreen` reads it, and two spellings of it would be a line the user
     * never sees.
     */
    const val UNAVAILABLE_REASON = "relay_unavailable"

    /** What to do with the credentials we did (or did not) get. */
    sealed interface Plan {
        /**
         * Open the peer connection with this config; [CallMediaPlatform.IceConfig.relayOnly]
         * carries the policy.
         */
        data class Open(val ice: CallMediaPlatform.IceConfig) : Plan

        /**
         * The setting is on and there is no relay to force the call through: end it, say so,
         * connect nothing.
         */
        data object Unavailable : Plan
    }

    fun plan(relayOnly: Boolean, fetched: CallMediaPlatform.IceConfig?): Plan = when {
        !relayOnly -> Plan.Open(fetched ?: CallMediaPlatform.IceConfig(null, null, emptyList()))
        fetched == null || !fetched.hasUsableRelay() -> Plan.Unavailable
        else -> Plan.Open(fetched.copy(relayOnly = true))
    }

    /**
     * A relay is a `turn:`/`turns:` URI plus the credentials to allocate on it. A `stun:` URI
     * is not one (STUN only tells you your own address; it relays nothing), and a `turn:` URI
     * with no username or password is not one either — libwebrtc would accept that server, fail
     * the allocation quietly, gather no candidate at all under a RELAY policy, and leave the
     * call ringing until it timed out. Ending at once with the reason is the honest form of the
     * same outcome.
     *
     * Scheme comparison is [isRelayUri]'s job, and deliberately not this function's own inline
     * test any more — see there for what that cost.
     */
    private fun CallMediaPlatform.IceConfig.hasUsableRelay(): Boolean = !username.isNullOrBlank() &&
        !credential.isNullOrBlank() &&
        uris.any(::isRelayUri)

    /**
     * Whether [uri] names a RELAY — a `turn:`/`turns:` server — rather than a STUN server,
     * which only tells you your own address and forwards nothing.
     *
     * Scheme comparison is case-insensitive because URI schemes are; this server emits
     * lowercase today, and a privacy switch that hinges on that is one waiting for a different
     * server.
     */
    fun isRelayUri(uri: String): Boolean = uri.startsWith("turn:", ignoreCase = true) || uri.startsWith("turns:", ignoreCase = true)
}
