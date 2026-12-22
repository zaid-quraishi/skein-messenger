package chat.skein.android.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import chat.skein.media.MAX_PICK
import chat.skein.platform.TrustedExcursions
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** The activity-result registry, behind a suspending call. */
class ActivityMediaPickers(
    /**
     * A picker is a trusted excursion: opened, it must not relock the app, and its result ends
     * the excursion. Permission prompts are not: a dialog-themed Activity pauses this one
     * without stopping it.
     */
    private val excursions: TrustedExcursions = TrustedExcursions(),
) {

    private val pending = AtomicReference<CancellableContinuation<Uri?>?>(null)
    private val pendingCapture = AtomicReference<CancellableContinuation<Boolean>?>(null)
    private val pendingMany = AtomicReference<CancellableContinuation<List<Uri>>?>(null)

    private var visual: ActivityResultLauncher<PickVisualMediaRequest>? = null
    private var visuals: ActivityResultLauncher<PickVisualMediaRequest>? = null
    private var document: ActivityResultLauncher<Array<String>>? = null
    private var audio: ActivityResultLauncher<String>? = null
    private var camera: ActivityResultLauncher<String>? = null
    private var location: ActivityResultLauncher<String>? = null
    private var takePicture: ActivityResultLauncher<Uri>? = null
    private var takeVideo: ActivityResultLauncher<Uri>? = null
    private var granted: CancellableContinuation<Boolean>? = null
    private var context: Context? = null

    fun attach(activity: ComponentActivity) {
        // `registerForActivityResult` on a ComponentActivity is lifecycle-aware and must be
        // called before STARTED — hence onCreate, and hence no manual unregister.
        context = activity.applicationContext
        visual = activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia(), ::deliver)
        visuals = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK), ::deliverMany)
        document = activity.registerForActivityResult(ActivityResultContracts.OpenDocument(), ::deliver)
        audio = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            granted?.takeIf { it.isActive }?.resume(allowed)
            granted = null
        }
        camera = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            granted?.takeIf { it.isActive }?.resume(allowed)
            granted = null
        }
        location = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            granted?.takeIf { it.isActive }?.resume(allowed)
            granted = null
        }
        takePicture = activity.registerForActivityResult(ActivityResultContracts.TakePicture(), ::deliverCapture)
        takeVideo = activity.registerForActivityResult(CaptureVideoCapped(), ::deliverCapture)
    }

    /**
     * Drops the launchers of the Activity going away. With [changingConfigurations] (its
     * `isChangingConfigurations`), whatever waits keeps waiting for the rebuilt Activity's
     * launchers; otherwise it is resolved as cancelled, so no coroutine waits on a registry
     * that is gone.
     */
    fun detach(changingConfigurations: Boolean = false) {
        visual = null
        visuals = null
        document = null
        audio = null
        camera = null
        location = null
        takePicture = null
        takeVideo = null
        context = null
        if (changingConfigurations) return
        granted?.takeIf { it.isActive }?.resume(false)
        granted = null
        // Resume anything still waiting rather than leaking a coroutine that can never be
        // completed: the registry that would have called back is gone with the Activity.
        deliver(null)
        deliverCapture(false)
        deliverMany(emptyList())
    }

    /** Images and video: one contract covers both, which is why there is one entry point. */
    suspend fun pickVisual(): Uri? = launch {
        val launcher = visual ?: return@launch false
        launcher.launch(
            PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                .build(),
        )
        true
    }

    suspend fun pickDocument(): Uri? = launch {
        // `*/*` rather than an allow-list: the server decides what it accepts from the bytes,
        // and a client-side MIME filter here would only hide files from the user that the
        // server would have taken.
        val launcher = document ?: return@launch false
        launcher.launch(arrayOf("*/*"))
        true
    }

    /**
     * `RECORD_AUDIO`, requested at the moment the microphone is first tapped.
     *
     * The one dangerous permission this feature needs, and it follows the rule
     * `POST_NOTIFICATIONS` already follows in `MainActivity`: asked when the user has done
     * something that makes the reason obvious, never at launch, because a prompt shown before
     * the user knows what the app is gets denied and denial is sticky.
     */
    suspend fun ensureAudioPermission(): Boolean = withContext(Dispatchers.Main.immediate) {
        val app = context ?: return@withContext false
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            return@withContext true
        }
        val launcher = audio ?: return@withContext false
        suspendCancellableCoroutine { continuation ->
            granted?.takeIf { it.isActive }?.resume(false)
            granted = continuation
            continuation.invokeOnCancellation { if (granted === continuation) granted = null }
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * COARSE only: a chat location is "roughly here", and the finer grant buys nothing a
     * recipient could see at message precision.
     */
    suspend fun ensureLocationPermission(): Boolean = withContext(Dispatchers.Main.immediate) {
        val app = context ?: return@withContext false
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            return@withContext true
        }
        val launcher = location ?: return@withContext false
        suspendCancellableCoroutine { continuation ->
            granted?.takeIf { it.isActive }?.resume(false)
            granted = continuation
            continuation.invokeOnCancellation { if (granted === continuation) granted = null }
            launcher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }

    suspend fun ensureCameraPermission(): Boolean = withContext(Dispatchers.Main.immediate) {
        val app = context ?: return@withContext false
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            return@withContext true
        }
        val launcher = camera ?: return@withContext false
        suspendCancellableCoroutine { continuation ->
            granted?.takeIf { it.isActive }?.resume(false)
            granted = continuation
            continuation.invokeOnCancellation { if (granted === continuation) granted = null }
            launcher.launch(Manifest.permission.CAMERA)
        }
    }

    /**
     * The camera app writes a photo or a video into [output]; true when it saved one. A
     * trusted excursion like a picker, so coming back does not relock. False, with nothing
     * launched, when no Activity is attached or no camera app can take the intent.
     */
    suspend fun capture(output: Uri, video: Boolean): Boolean = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            pendingCapture.getAndSet(continuation)?.takeIf { it.isActive }?.resume(false)
            continuation.invokeOnCancellation { pendingCapture.compareAndSet(continuation, null) }
            excursions.begin()
            val launcher = if (video) takeVideo else takePicture
            if (launcher == null) {
                deliverCapture(false)
            } else {
                runCatching { launcher.launch(output) }.onFailure { deliverCapture(false) }
            }
        }
    }

    suspend fun pickVisuals(): List<Uri> = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            pendingMany.getAndSet(continuation)?.takeIf { it.isActive }?.resume(emptyList())
            continuation.invokeOnCancellation { pendingMany.compareAndSet(continuation, null) }
            excursions.begin()
            val launcher = visuals
            if (launcher == null) {
                deliverMany(emptyList())
            } else {
                launcher.launch(
                    PickVisualMediaRequest.Builder().setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo).build(),
                )
            }
        }
    }

    private fun deliverMany(uris: List<Uri>) {
        val waiting = pendingMany.getAndSet(null) ?: return
        excursions.end()
        waiting.takeIf { it.isActive }?.resume(uris)
    }

    private fun deliverCapture(saved: Boolean) {
        val waiting = pendingCapture.getAndSet(null) ?: return
        excursions.end()
        waiting.takeIf { it.isActive }?.resume(saved)
    }

    private fun deliver(uri: Uri?) {
        val waiting = pending.getAndSet(null) ?: return
        excursions.end()
        waiting.takeIf { it.isActive }?.resume(uri)
    }

    /** [start] returns false when there is no Activity attached to launch from. */
    private suspend fun launch(start: () -> Boolean): Uri? = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            // One picker at a time. A second request while one is open resolves the first as
            // cancelled rather than queueing it — two system pickers cannot be open at once
            // anyway, and a queued one would open unprompted after the user finished.
            pending.getAndSet(continuation)?.takeIf { it.isActive }?.resume(null)
            continuation.invokeOnCancellation { pending.compareAndSet(continuation, null) }
            excursions.begin()
            if (!start()) deliver(null)
        }
    }
}
