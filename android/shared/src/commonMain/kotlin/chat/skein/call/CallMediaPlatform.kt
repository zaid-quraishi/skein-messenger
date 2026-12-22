package chat.skein.call

/**
 * The media seam: everything WebRTC-shaped the state machine must be able to ask for, and
 * nothing else. The Android actual wraps libwebrtc; JVM tests drive [CallMachine] and the
 * controller with a fake.
 */
interface CallMediaPlatform {

    /**
     * ICE server config, as minted by the server's TURN endpoint (may be empty: host/STUN
     * only).
     *
     * [relayOnly] is force relay crossing this seam as a boolean rather than a WebRTC enum: the
     * decision that produces it is pure and JVM-tested ([RelayPolicy]), and only the Android
     * actual knows that "relay only" is spelled `PeerConnection.IceTransportsType.RELAY`. It is
     * never true beside a config holding no relay URI — [RelayPolicy] ends the call instead of
     * opening one that cannot connect.
     */
    data class IceConfig(val username: String?, val credential: String?, val uris: List<String>, val relayOnly: Boolean = false)

    interface Session {
        /**
         * Create the local audio (+camera when the session is video) + peer, produce an SDP
         * OFFER. Caller side.
         */
        suspend fun createOffer(): String

        /**
         * Create the local audio (+camera when video) + peer against a remote OFFER, produce
         * the ANSWER. Callee side.
         */
        suspend fun createAnswer(remoteOfferSdp: String): String

        /** Apply the remote ANSWER to a peer that produced the offer. */
        suspend fun applyAnswer(remoteAnswerSdp: String)

        suspend fun addRemoteIce(candidate: String)

        fun setMuted(muted: Boolean)

        fun setSpeaker(on: Boolean)

        /** Video sessions only: keep the call, stop/resume the camera track. */
        fun setCameraEnabled(on: Boolean)

        /** Video sessions only: front/back flip. */
        fun switchCamera()

        fun close()
    }

    /**
     * Open a session. [video] attaches a camera track beside the audio one; [onLocalIce] fires
     * for every locally-gathered candidate (the caller relays each through the REST relay);
     * [onMediaFailed] fires when the connection state reaches failed — the controller ends the
     * call with reason `failed`.
     */
    fun open(ice: IceConfig, video: Boolean, onLocalIce: (String) -> Unit, onMediaFailed: () -> Unit): Session
}
