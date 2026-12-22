package chat.skein.android.lock

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import chat.skein.platform.AppLockBiometric
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.AppLockBiometricProbeResult
import chat.skein.platform.AppLockBiometricResult
import chat.skein.platform.TrustedExcursions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.concurrent.Executor
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.resume

class AndroidAppLockBiometric(
    private val application: Context,
    /**
     * The enable prompt, run from the App lock page, is a trusted excursion; the lock screen's
     * own prompt is not — it only ever runs while already Locked.
     */
    private val excursions: TrustedExcursions = TrustedExcursions(),
) : AppLockBiometric {

    private var activity: WeakReference<FragmentActivity> = WeakReference(null)

    /** The prompt currently on screen, if any — what [cancel] dismisses. */
    private var activePrompt: BiometricPrompt? = null

    fun attach(activity: FragmentActivity) {
        this.activity = WeakReference(activity)
    }

    /** Released in `onDestroy`, [AndroidDeviceAuth.detach]'s own reason. */
    fun detach() {
        activity = WeakReference(null)
    }

    override val availability: AppLockBiometricAvailability
        get() = when (BiometricManager.from(application).canAuthenticate(BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> AppLockBiometricAvailability.Ready
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> AppLockBiometricAvailability.NoneSaved
            else -> AppLockBiometricAvailability.NoHardware
        }

    /**
     * Turns fingerprint unlock on: a fresh key and one successful prompt with it.
     *
     * Fresh every time: a key left behind by an earlier enable that was cancelled — nothing
     * deletes it, because `al_bio` was never set — may since have been invalidated by a new
     * enrolment, and reusing it would fail at `Cipher.init` on every later attempt, so
     * fingerprint unlock could never be turned on again. And a prompt that does not match
     * deletes the key it made, so nothing is left behind to go stale.
     */
    override suspend fun enable(): Boolean = withContext(Dispatchers.Main.immediate) {
        val host = activity.get() ?: return@withContext false
        if (availability != AppLockBiometricAvailability.Ready) return@withContext false

        disable()
        val key = runCatching { createKey() }.getOrNull() ?: return@withContext false
        val cipher = runCatching { encryptCipherFor(key) }.getOrNull()
        if (cipher == null) {
            disable()
            return@withContext false
        }

        excursions.begin()
        val result = try {
            runPrompt(
                host = host,
                titleRes = chat.skein.android.R.string.app_lock_bio_enable_title,
                negativeRes = chat.skein.android.R.string.app_lock_bio_cancel,
                cipher = cipher,
            )
        } finally {
            excursions.end()
        }
        (result == AppLockBiometricResult.Matched).also { matched -> if (!matched) disable() }
    }

    override suspend fun probe(): AppLockBiometricProbeResult = withContext(Dispatchers.Default) {
        val key = getExistingKey() ?: return@withContext AppLockBiometricProbeResult.Invalidated
        if (runCatching { encryptCipherFor(key) }.isFailure) AppLockBiometricProbeResult.Invalidated else AppLockBiometricProbeResult.Ok
    }

    override suspend fun authenticate(): AppLockBiometricResult = withContext(Dispatchers.Main.immediate) {
        val host = activity.get() ?: return@withContext AppLockBiometricResult.Unavailable
        // A key that is simply gone is an invalidation, [probe]'s own rule: the caller turns
        // fingerprint unlock off rather than offering a finger that can never open.
        val key = getExistingKey() ?: return@withContext AppLockBiometricResult.Invalidated
        val cipher = runCatching { encryptCipherFor(key) }.getOrNull()
            ?: return@withContext AppLockBiometricResult.Invalidated

        runPrompt(
            host = host,
            titleRes = chat.skein.android.R.string.app_lock_bio_title,
            negativeRes = chat.skein.android.R.string.app_lock_bio_use_pin,
            cipher = cipher,
        )
    }

    /**
     * Shared by [enable] and [authenticate] — same prompt shape, different title/button text.
     */
    private suspend fun runPrompt(host: FragmentActivity, titleRes: Int, negativeRes: Int, cipher: Cipher): AppLockBiometricResult =
        suspendCancellableCoroutine { continuation ->
            val executor = Executor { it.run() }

            val prompt = BiometricPrompt(
                host,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        activePrompt = null
                        if (continuation.isActive) continuation.resume(AppLockBiometricResult.Matched)
                    }

                /*
                 * Every error is Cancelled: a dismissal, "Use PIN", a timeout, the app leaving
                 * the foreground, and the system's own fingerprint lockout (ERROR_LOCKOUT /
                 * ERROR_LOCKOUT_PERMANENT) alike.
                 */
                    override fun onAuthenticationError(code: Int, message: CharSequence) {
                        activePrompt = null
                        if (continuation.isActive) continuation.resume(AppLockBiometricResult.Cancelled)
                    }
                },
            )
            activePrompt = prompt

            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(host.getString(titleRes))
                .setNegativeButtonText(host.getString(negativeRes))
                .setAllowedAuthenticators(BIOMETRIC_STRONG)
                .build()

            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))

            continuation.invokeOnCancellation {
                activePrompt = null
                prompt.cancelAuthentication()
            }
        }

    /**
     * Dismisses an in-flight prompt without resuming it as a match. A no-op with nothing in
     * flight — the cancellation itself resolves the waiting [authenticate] call to
     * [AppLockBiometricResult .Cancelled] through
     * [BiometricPrompt.AuthenticationCallback.onAuthenticationError].
     */
    override fun cancel() {
        activePrompt?.cancelAuthentication()
        activePrompt = null
    }

    override fun disable() {
        runCatching { keyStore().deleteEntry(KEY_ALIAS) }
    }

    // --- Keystore plumbing ---------------------------------------------------------------

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }

    private fun getExistingKey(): SecretKey? {
        val store = keyStore()
        if (!store.containsAlias(KEY_ALIAS)) return null
        return runCatching { store.getKey(KEY_ALIAS, null) as? SecretKey }
            .getOrElse { if (it is UnrecoverableKeyException) null else throw it }
    }

    private fun createKey(): SecretKey = run {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            // Explicit, so nobody flips it later: an enrolment change is exactly what this key
            // exists to detect.
            .setInvalidatedByBiometricEnrollment(true)

        // API 30+: AUTH_BIOMETRIC_STRONG, timeout 0 — require it on every use. Below API 30,
        // leaving setUserAuthenticationValidityDurationSeconds unset (default -1) is what
        // requires a fresh CryptoObject/biometric for every use; never AUTH_DEVICE_CREDENTIAL
        // either way.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        }

        generator.init(builder.build())
        generator.generateKey()
    }

    private fun encryptCipherFor(key: SecretKey): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "skein_app_lock_bio"
        const val TRANSFORMATION =
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"
    }
}
