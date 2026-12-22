package chat.skein.android.call

import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

/**
 * libwebrtc's observer interfaces predate default methods; these two bases absorb the
 * callbacks an audio-only client has no use for so the real code overrides only what it
 * reads. No logic lives here on purpose.
 *
 * `EmptyFunctionBlock` is suppressed at the file level, and the suppression IS the design:
 * every empty body below is a deliberate absorption of a callback this product does not read,
 * which is the entire reason these two bases exist. detekt's rule is right in general and
 * inverted here — a body that gained a statement would mean the base had grown behaviour it
 * must not have. Fourteen of them were the whole of this module's detekt failure, standing
 * red since the calls phase; naming them here is what makes the module's gate mean something
 * again, and it is scoped to this file rather than to a baseline that would absorb the next
 * genuine finding silently.
 */
@Suppress("EmptyFunctionBlock")
internal abstract class EmptyPeerObserver : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState) {}

    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}

    override fun onIceConnectionReceivingChange(receiving: Boolean) {}

    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}

    override fun onIceCandidate(candidate: IceCandidate) {}

    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}

    override fun onAddStream(stream: MediaStream) {}

    override fun onRemoveStream(stream: MediaStream) {}

    override fun onDataChannel(channel: DataChannel) {}

    override fun onRenegotiationNeeded() {}
}

@Suppress("EmptyFunctionBlock")
internal abstract class EmptySdpObserver : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}

    override fun onSetSuccess() {}

    override fun onCreateFailure(error: String?) {}

    override fun onSetFailure(error: String?) {}
}
