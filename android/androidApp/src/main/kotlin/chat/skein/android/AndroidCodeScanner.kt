package chat.skein.android

import android.app.Activity
import chat.skein.platform.CodeScanner
import chat.skein.platform.TrustedExcursions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * The QR scanner, out of process.
 *
 * The Google code scanner runs the camera inside Play Services' own process and hands back a
 * decoded string. This app therefore opens no camera, requests no permission, draws no preview
 * surface and writes no runtime-grant flow — the manifest keeps `INTERNET`,
 * `POST_NOTIFICATIONS` and `RECORD_AUDIO` and gains nothing. Every bundled alternative fails
 * that test by construction: an in-process camera means a dangerous permission, a denial path
 * and a preview lifecycle, which is more code and a larger manifest for the same string.
 */
class AndroidCodeScanner(
    /**
     * The GMS scanner is a trusted excursion: the app lock must not relock while it is open,
     * and must count its end as a departure if it ends in the background.
     */
    private val excursions: TrustedExcursions = TrustedExcursions(),
) : CodeScanner {

    private val pending = AtomicReference<CancellableContinuation<String?>?>(null)
    private var activity: Activity? = null

    fun attach(activity: Activity) {
        this.activity = activity
    }

    fun detach() {
        activity = null
        // Resume anything still waiting rather than leaking a coroutine that can never
        // complete: the Activity that would have delivered the result is gone.
        deliver(null)
    }

    override suspend fun scan(): String? = withContext(Dispatchers.Main.immediate) {
        val host = activity ?: return@withContext null
        suspendCancellableCoroutine { continuation ->
            // One scanner at a time, following the pickers' rule: a second request while one
            // is open resolves the first as cancelled rather than queueing it, because two
            // scanners cannot be open at once and a queued one would open unprompted.
            pending.getAndSet(continuation)?.takeIf { it.isActive }?.resume(null)
            continuation.invokeOnCancellation { pending.compareAndSet(continuation, null) }
            excursions.begin()
            runCatching {
                GmsBarcodeScanning.getClient(host, OPTIONS)
                    .startScan()
                    .addOnSuccessListener { barcode -> deliver(barcode.rawValue) }
                    .addOnCanceledListener { deliver(null) }
                    // Includes the case this machine will actually hit: Play Services too old
                    // to deliver the scanner module.
                    .addOnFailureListener { deliver(null) }
            }.onFailure { deliver(null) }
        }
    }

    private fun deliver(value: String?) {
        val waiting = pending.getAndSet(null) ?: return
        excursions.end()
        waiting.takeIf { it.isActive }?.resume(value)
    }

    private companion object {
        /**
         * QR only. Narrowed deliberately rather than accepting every symbology GMS can read:
         * the pairing code is displayed as a QR, and a scanner that also decodes barcodes off
         * packaging is a scanner that hands `LinkDeviceViewModel` more arbitrary strings to
         * refuse. `enableAutoZoom` because the code is being read off a screen at desk
         * distance, which is the case it was added for.
         */
        val OPTIONS: GmsBarcodeScannerOptions = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
    }
}
