package chat.skein.call

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The renderer slot: everything the in-call screen needs to paint video, and nothing else. Same
 * interface-plus-DI shape as [CallMediaPlatform] — the Android implementation owns
 * `SurfaceViewRenderer`s and the shared EGL context; no platform type crosses this boundary,
 * and `:shared` keeps shipping zero `expect`/`actual`.
 *
 * Track plumbing is a private conversation between the platform's [CallMediaPlatform] actual
 * and its [CallVideoUi] actual (they are the same object on Android); the shared layer only
 * ever asks "is there remote video?" and "paint it here".
 */
interface CallVideoUi {

    /** True while the live session holds a remote video track with frames flowing. */
    val hasRemoteVideo: StateFlow<Boolean>

    /** True while the local camera track exists and is enabled (drives the toggle icon). */
    val hasLocalVideo: StateFlow<Boolean>

    /** The peer's camera, full-bleed. Renders nothing when no remote track exists. */
    @Composable
    fun RemoteVideo(modifier: Modifier)

    /** This device's camera preview. Renders nothing when the camera is off. */
    @Composable
    fun LocalPreview(modifier: Modifier)
}

/** The defaulted [Platform.callVideo]: no camera stack, nothing to paint. */
object NoCallVideoUi : CallVideoUi {
    override val hasRemoteVideo: StateFlow<Boolean> = MutableStateFlow(false)
    override val hasLocalVideo: StateFlow<Boolean> = MutableStateFlow(false)

    @Composable
    override fun RemoteVideo(modifier: Modifier) = Unit

    @Composable
    override fun LocalPreview(modifier: Modifier) = Unit
}
