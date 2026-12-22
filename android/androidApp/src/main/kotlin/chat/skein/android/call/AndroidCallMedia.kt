package chat.skein.android.call

import android.content.Context
import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import chat.skein.call.CallMediaPlatform
import chat.skein.call.CallVideoUi
import chat.skein.call.RelayPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The libwebrtc actual behind the CallMediaPlatform seam: one audio track always, one camera
 * track when the session is video. Opus and hardware AEC stay libwebrtc's defaults, and so does
 * 1:1 bandwidth adaptation — no simulcast.
 *
 * This object is also the [CallVideoUi] actual: track plumbing between capture and render is a
 * private conversation inside this file, so no WebRTC type ever crosses the shared seam. The
 * [EglBase] is a property rather than a builder-local because the renderers must share the
 * encoder/decoder GL context.
 */
class AndroidCallMedia(private val context: Context) :
    CallMediaPlatform,
    CallVideoUi {

    private val egl: EglBase by lazy { EglBase.create() }

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions(),
        )
        PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    private val localTrack = MutableStateFlow<VideoTrack?>(null)
    private val remoteTrack = MutableStateFlow<VideoTrack?>(null)
    private val localEnabled = MutableStateFlow(false)
    private val frontCamera = MutableStateFlow(true)

    override val hasRemoteVideo: StateFlow<Boolean> get() = remoteTrackPresent
    private val remoteTrackPresent = MutableStateFlow(false)

    override val hasLocalVideo: StateFlow<Boolean> get() = localEnabled.asStateFlow()

    @Composable
    override fun RemoteVideo(modifier: Modifier) {
        val track by remoteTrack.collectAsState()
        TrackSurface(track, mirror = false, modifier)
    }

    @Composable
    override fun LocalPreview(modifier: Modifier) {
        val track by localTrack.collectAsState()
        val front by frontCamera.collectAsState()
        TrackSurface(track, mirror = front, modifier, overlay = true)
    }

    /**
     * One renderer, sunk into whatever track is current. The sink moves when the track changes
     * (a re-open within one composition lifetime) and the renderer releases with the
     * composition — release order matters: remove the sink first, or libwebrtc delivers a
     * frame into a released GL surface.
     */
    @Composable
    private fun TrackSurface(track: VideoTrack?, mirror: Boolean, modifier: Modifier, overlay: Boolean = false) {
        if (track == null) return
        val sunk = remember { arrayOfNulls<VideoTrack>(1) }
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    init(egl.eglBaseContext, null)
                    setEnableHardwareScaler(true)
                    // FILL, not the default BALANCED: a 4:3 camera inside a 9:20 phone leaves
                    // most of the surface undrawn under any fit scaling, and an undrawn
                    // SurfaceView region shows the window behind it rather than this scaffold's
                    // black. Cropping is the full-bleed idiom anyway. (No view background here:
                    // an opaque background is drawn over a SurfaceView's punch-through and
                    // hides the video completely.)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                    // Two overlapping same-layer SurfaceViews have UNDEFINED relative z-order;
                    // the corner self-view must be marked a media overlay or it composites
                    // behind the full-bleed remote on the answerer.
                    if (overlay) setZOrderMediaOverlay(true)
                }
            },
            update = { renderer ->
                renderer.setMirror(mirror)
                if (sunk[0] !== track) {
                    sunk[0]?.let { runCatching { it.removeSink(renderer) } }
                    runCatching { track.addSink(renderer) }
                    sunk[0] = track
                }
            },
            onRelease = { renderer ->
                sunk[0]?.let { runCatching { it.removeSink(renderer) } }
                sunk[0] = null
                renderer.release()
            },
        )
    }

    // --- CallMediaPlatform -------------------------------------------------------

    override fun open(
        ice: CallMediaPlatform.IceConfig,
        video: Boolean,
        onLocalIce: (String) -> Unit,
        onMediaFailed: () -> Unit,
    ): CallMediaPlatform.Session = Session(ice, video, onLocalIce, onMediaFailed)

    private inner class Session(
        ice: CallMediaPlatform.IceConfig,
        private val video: Boolean,
        private val onLocalIce: (String) -> Unit,
        private val onMediaFailed: () -> Unit,
    ) : CallMediaPlatform.Session {

        private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private var audioSource: AudioSource? = null
        private var audioTrack: AudioTrack? = null
        private var videoSource: VideoSource? = null
        private var videoTrack: VideoTrack? = null
        private var capturer: CameraVideoCapturer? = null
        private var textureHelper: SurfaceTextureHelper? = null

        private val servers: List<PeerConnection.IceServer> = ice.uris.map { uri ->
            val builder = PeerConnection.IceServer.builder(uri)
            // `RelayPolicy`'s own predicate rather than a second spelling of it: the policy has
            // already allowed this call because one of these URIs is a relay, and a media layer
            // that credentials a narrower set than the policy counted hands libwebrtc a relay
            // it cannot allocate on — zero candidates under a RELAY transport policy, and a
            // call that dies with no reason on screen.
            if (RelayPolicy.isRelayUri(uri) && ice.username != null && ice.credential != null) {
                builder.setUsername(ice.username).setPassword(ice.credential)
            }
            builder.createIceServer()
        }

        private val peer: PeerConnection = requireNotNull(
            factory.createPeerConnection(
                PeerConnection.RTCConfiguration(servers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    iceTransportsType = iceTransports(ice.relayOnly)
                },
                object : EmptyPeerObserver() {
                    override fun onIceCandidate(candidate: IceCandidate) {
                        onLocalIce("${candidate.sdpMid} ${candidate.sdpMLineIndex} ${candidate.sdp}")
                    }

                    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                        if (newState == PeerConnection.PeerConnectionState.FAILED) onMediaFailed()
                    }

                    // Unified plan: the peer's tracks arrive here. Audio plays itself; a video
                    // track is handed to the renderer flows.
                    override fun onTrack(transceiver: RtpTransceiver) {
                        val track = transceiver.receiver.track() as? VideoTrack ?: return
                        remoteTrack.value = track
                        remoteTrackPresent.value = true
                    }
                },
            ),
        ) { "libwebrtc refused a peer connection" }

        private fun attachLocalAudio() {
            if (audioTrack != null) return
            val source = factory.createAudioSource(MediaConstraints())
            val track = factory.createAudioTrack("skein-audio", source)
            peer.addTrack(track, listOf("skein"))
            audioSource = source
            audioTrack = track
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        }

        /**
         * Front camera by default, 720p30 requested — libwebrtc's bandwidth estimation owns
         * what is actually sent. Consent was verified by the controller before this session
         * existed, so a capture failure here is a device problem, reported as media failure
         * rather than swallowed.
         */
        private fun attachLocalVideo() {
            if (!video || videoTrack != null) return
            val enumerator = Camera2Enumerator(context)
            val name = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: enumerator.deviceNames.firstOrNull() ?: return
            frontCamera.value = enumerator.isFrontFacing(name)
            val cap = enumerator.createCapturer(name, null) ?: return
            val helper = SurfaceTextureHelper.create("SkeinCapture", egl.eglBaseContext)
            val source = factory.createVideoSource(cap.isScreencast)
            cap.initialize(helper, context.applicationContext, source.capturerObserver)
            cap.startCapture(1280, 720, 30)
            val track = factory.createVideoTrack("skein-video", source)
            peer.addTrack(track, listOf("skein"))
            capturer = cap
            textureHelper = helper
            videoSource = source
            videoTrack = track
            localTrack.value = track
            localEnabled.value = true
        }

        override suspend fun createOffer(): String {
            attachLocalAudio()
            attachLocalVideo()
            val offer = suspendSdp { observer -> peer.createOffer(observer, MediaConstraints()) }
            suspendSet { observer -> peer.setLocalDescription(observer, offer) }
            return offer.description
        }

        override suspend fun createAnswer(remoteOfferSdp: String): String {
            attachLocalAudio()
            attachLocalVideo()
            suspendSet { observer ->
                peer.setRemoteDescription(observer, SessionDescription(SessionDescription.Type.OFFER, terminated(remoteOfferSdp)))
            }
            val answer = suspendSdp { observer -> peer.createAnswer(observer, MediaConstraints()) }
            suspendSet { observer -> peer.setLocalDescription(observer, answer) }
            return answer.description
        }

        override suspend fun applyAnswer(remoteAnswerSdp: String) {
            suspendSet { observer ->
                peer.setRemoteDescription(observer, SessionDescription(SessionDescription.Type.ANSWER, terminated(remoteAnswerSdp)))
            }
        }

        override suspend fun addRemoteIce(candidate: String) {
            val parts = candidate.split(' ', limit = 3)
            if (parts.size != 3) return
            peer.addIceCandidate(IceCandidate(parts[0], parts[1].toIntOrNull() ?: 0, parts[2]))
        }

        override fun setMuted(muted: Boolean) {
            audioTrack?.setEnabled(!muted)
        }

        override fun setSpeaker(on: Boolean) {
            audioManager.isSpeakerphoneOn = on
        }

        override fun setCameraEnabled(on: Boolean) {
            val track = videoTrack ?: return
            track.setEnabled(on)
            // Stop the hardware too — a disabled track that keeps capturing keeps the camera
            // indicator on, which reads as spying.
            if (on) capturer?.startCapture(1280, 720, 30) else runCatching { capturer?.stopCapture() }
            localEnabled.value = on
        }

        override fun switchCamera() {
            capturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFront: Boolean) {
                    frontCamera.value = isFront
                }

                override fun onCameraSwitchError(errorDescription: String?) = Unit
            })
        }

        override fun close() {
            // Renderer flows first so composables stop sinking before tracks die.
            localTrack.value = null
            remoteTrack.value = null
            remoteTrackPresent.value = false
            localEnabled.value = false
            runCatching { capturer?.stopCapture() }
            runCatching { peer.close() }
            runCatching { capturer?.dispose() }
            runCatching { textureHelper?.dispose() }
            runCatching { videoTrack?.dispose() }
            runCatching { videoSource?.dispose() }
            runCatching { audioTrack?.dispose() }
            runCatching { audioSource?.dispose() }
            audioManager.mode = AudioManager.MODE_NORMAL
            audioManager.isSpeakerphoneOn = false
        }
    }

    /**
     * SDP is line-oriented and libwebrtc's parser requires the FINAL line terminated too; the
     * server's TrimStrings exemption preserves it end-to-end, and this belt restores it if any
     * other hop (an older server, a proxy) trims trailing whitespace again. The native error
     * for a missing final CRLF is the famously misleading "SessionDescription is NULL." on a
     * perfectly-formed description.
     */
    private fun terminated(sdp: String): String = if (sdp.endsWith("\n")) sdp else sdp + "\r\n"

    private fun iceTransports(relayOnly: Boolean): PeerConnection.IceTransportsType =
        if (relayOnly) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL

    private suspend fun suspendSdp(op: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { cont ->
        op(object : EmptySdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) = cont.resume(sdp)

            override fun onCreateFailure(error: String?) = cont.resumeWithException(IllegalStateException(error ?: "sdp create failed"))
        })
    }

    private suspend fun suspendSet(op: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { cont ->
        op(object : EmptySdpObserver() {
            override fun onSetSuccess() = cont.resume(Unit)

            override fun onSetFailure(error: String?) = cont.resumeWithException(IllegalStateException(error ?: "sdp set failed"))
        })
    }
}
