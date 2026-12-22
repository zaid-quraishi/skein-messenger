package chat.skein.android.lock

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import chat.skein.platform.DeviceAuth
import chat.skein.platform.TrustedExcursions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * The device's own credential, in front of a locked chat.
 *
 * Not `BIOMETRIC_STRONG`. This gate protects a chat from the person holding the unlocked phone,
 * and the threat model stops exactly there — it is not protecting a key, so Class-3 hardware is
 * not the bar. Including `DEVICE_CREDENTIAL` is what makes the feature exist at all on the very
 * large number of handsets with a PIN and no fingerprint, and it is what the system prompt
 * falls back to when a finger fails.
 */
class AndroidDeviceAuth(
    private val application: Context,
    /**
     * The prompt, and the screen-lock credential Activity it can fall back to, are a trusted
     * excursion for the app lock.
     */
    private val excursions: TrustedExcursions = TrustedExcursions(),
) : DeviceAuth {

    private var activity: WeakReference<FragmentActivity> = WeakReference(null)

    fun attach(activity: FragmentActivity) {
        this.activity = WeakReference(activity)
    }

    /**
     * Released in `onDestroy`, like every other Activity-scoped seam here. The weak reference
     * means this is belt rather than braces — but an Activity that is finishing must not be
     * handed to a prompt that is about to open.
     */
    fun detach() {
        activity = WeakReference(null)
    }

    override val available: Boolean
        get() = BiometricManager.from(application)
            .canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS

    override suspend fun authenticate(): Boolean = withContext(Dispatchers.Main.immediate) {
        val host = activity.get() ?: return@withContext false
        excursions.begin()
        var passed = false
        try {
            passed = prompt(host)
            passed
        } finally {
            excursions.end(returning = passed)
        }
    }

    private suspend fun prompt(host: FragmentActivity): Boolean = suspendCancellableCoroutine { continuation ->
        val executor = Executor { it.run() }

        val prompt = BiometricPrompt(
            host,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (continuation.isActive) continuation.resume(true)
                }

                    /*
                     * A dismissal, a lockout and a hardware error are one answer: the user did
                     * not prove they may see this.
                     */
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    if (continuation.isActive) continuation.resume(false)
                }
            },
        )

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(host.getString(chat.skein.android.R.string.chat_lock_prompt_title))
            .setSubtitle(host.getString(chat.skein.android.R.string.chat_lock_prompt_subtitle))
            .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
            .build()

        prompt.authenticate(info)

        // Cancelling the caller (leaving the screen) takes the prompt with it, so a stale
        // system dialog cannot outlive the surface that asked.
        continuation.invokeOnCancellation { prompt.cancelAuthentication() }
    }
}
