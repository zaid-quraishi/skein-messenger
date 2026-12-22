package chat.skein.platform

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformLatest

/**
 * The entire platform seam. One hand-written interface, not a scattering of `expect fun`s.
 */
interface Platform {
    fun sqlDriver(): SqlDriver

    fun httpEngine(): HttpClientEngine

    val deviceName: String

    val appVersion: String
        get() = UNKNOWN_BUILD

    /**
     * What it runs on. [appVersion]'s rule exactly; Android answers `Build.VERSION.RELEASE`.
     */
    val osVersion: String
        get() = UNKNOWN_BUILD

    /**
     * This install's build NUMBER - Android's `versionCode`, the integer Play orders releases
     * by.
     *
     * Separate from [appVersion] because that one cannot be compared and must not be. It is a
     * display string: today it is `"1.0"`, tomorrow it could be `"1.2-rc2"`, and on any failure
     * it is the literal `"unknown"`. Ordering marketing strings is how a version gate ends up
     * deciding that `"1.10"` precedes `"1.9"`.
     */
    val appBuild: Long
        get() = UNKNOWN_BUILD_NUMBER

    val networkStatus: Flow<NetworkStatus>

    val outboxScheduler: OutboxScheduler

    val clock: Clock

    val media: MediaPlatform
        get() = NotImplementedMediaPlatform

    val startup: StartupReporter
        get() = NoopStartupReporter

    /**
     * QR pairing. Defaulted to [UnavailableCodeScanner] in the shape [media] and [startup]
     * already establish, so the JVM target and every existing test construct a [Platform] with
     * no scanner and no new boilerplate.
     */
    val codeScanner: CodeScanner
        get() = UnavailableCodeScanner

    val callMedia: chat.skein.call.CallMediaPlatform
        get() = UnavailableCallMedia

    val callVideo: chat.skein.call.CallVideoUi
        get() = chat.skein.call.NoCallVideoUi

    val emojiPicker: chat.skein.ui.EmojiPickerUi
        get() = chat.skein.ui.BasicEmojiPickerUi

    val window: WindowChrome
        get() = NoWindowChrome

    /**
     * Chat lock: the device's own authentication — a fingerprint, a face, or the screen-lock
     * credential — asked for before a locked conversation is opened or a lock is placed.
     */
    val deviceAuth: DeviceAuth
        get() = UnavailableDeviceAuth

    /**
     * Drawing one machine-readable code — [codeScanner]'s mirror image, and defaulted for
     * exactly its reason: "this platform cannot draw a QR" is a real answer, which the Profile
     * page takes by showing the link with Copy and no picture.
     *
     * A seam rather than an `expect fun` because that is this file's standing rule, and here it
     * also keeps the encoder where it belongs: `:shared` has no `androidMain`, so the ZXing
     * dependency lives in `:androidApp` beside the GMS scanner and never reaches the spine or
     * the JVM target.
     */
    val qr: QrEncoder
        get() = UnavailableQrEncoder

    /**
     * App lock: PIN hashing, and nothing else — no storage, no comparison policy, no lockout.
     * [AppLockRepository][chat.skein.data.AppLockRepository] owns all of that; this is purely
     * the KDF.
     */
    val appLockHasher: AppLockHasher
        get() = UnavailableAppLockHasher

    val appLockBiometric: AppLockBiometric
        get() = UnavailableAppLockBiometric

    val monotonicClock: MonotonicClock
        get() = ProcessMonotonicClock

    /**
     * The zero-byte splash-hold hint: `AppLockRepository` writes it before the first PIN hash
     * it stores and removes it after the last one is gone, so `MainActivity`'s
     * `setKeepOnScreenCondition` can learn "a PIN might be armed" from one `File.exists()` with
     * no main-thread SQLite open. Defaulted to a fresh [InMemoryAppLockMarker] in
     * [deviceAuth]'s shape — real Platforms that need the state to persist across accesses
     * (every one that ships) hold their own instance as a `val`, exactly as [outboxScheduler]
     * does, rather than relying on this default.
     */
    val appLockMarker: AppLockMarker
        get() = InMemoryAppLockMarker()

    /**
     * Where the platform's launch points report a trusted excursion: a picker, the scanner, a
     * share sheet, `ACTION_VIEW`, the Play update flow, a notification-settings screen, and
     * the two biometric prompts run from an unlocked session. Those launch points live in
     * `:androidApp`, far from the container that owns the relock timer, so they report here
     * and the container listens. `null` on platforms with no such launches — the JVM target,
     * where tests call the container directly.
     */
    val excursions: TrustedExcursions?
        get() = null

    /** Starting an update through this install's channel. */
    val updates: AppUpdater
        get() = NoAppUpdater
}

/**
 * The relay between a platform's trusted-excursion launch points and the app lock's relock
 * timer. [begin] right before an Activity is launched for a result or handed an intent; [end]
 * when its result arrives. `AppContainer` attaches itself once, at construction; until it has,
 * both are no-ops.
 */
class TrustedExcursions {
    @Volatile
    private var onBegin: () -> Unit = {}

    @Volatile
    private var onEnd: (returning: Boolean) -> Unit = {}

    fun attach(begin: () -> Unit, end: (returning: Boolean) -> Unit) {
        onBegin = begin
        onEnd = end
    }

    /**
     * A fire-and-forget launch ([around]) is out: it has no result, so the app coming back is
     * its end. `@PublishedApi` only because [around] is inline.
     */
    @Volatile
    @PublishedApi
    internal var endsOnResume: Boolean = false

    fun begin() = onBegin()

    /**
     * The excursion's result arrived. [returning] is a result that brings the app straight
     * back: a credential proven in the system's own PIN Activity (Android 7 to 10), which
     * finishes and resumes this app a moment after the answer is delivered.
     */
    fun end(returning: Boolean = false) {
        endsOnResume = false
        onEnd(returning)
    }

    /**
     * The host Activity resumed. Ends a fire-and-forget excursion ([around]) — a share sheet,
     * a viewer, the maps app, a settings screen. Most of them stop the app and are ended by
     * the return's ON_START anyway; a share sheet opens OVER the app on most phones, which
     * pauses it without stopping it, so no ON_START ever comes and only this ends it. A
     * result-carrying excursion ([begin]/[end] — a picker, a prompt) is not touched:
     * chat-lock's credential screen resumes the app under its prompt before the answer
     * arrives.
     */
    fun resumed() {
        if (endsOnResume) end()
    }

    /**
     * Runs a fire-and-forget [launch] as an excursion, ended by [resumed] or by the return to
     * the foreground; a launch that throws ends it at once, so a failed launch never exempts
     * the next Home press.
     */
    inline fun <T> around(launch: () -> T): T {
        begin()
        val result = try {
            launch()
        } catch (failure: Throwable) {
            end()
            throw failure
        }
        endsOnResume = true
        return result
    }
}

/** The answer a platform with no build metadata gives. See [Platform.appVersion]. */
private const val UNKNOWN_BUILD = "unknown"

/**
 * The answer a platform that cannot name its own build number gives. See [Platform.appBuild].
 *
 * Zero rather than -1 or null so the type stays a plain `Long`, and because every comparison
 * that matters is `installed < floor`: zero is BELOW every real floor, which is the dangerous
 * direction. [chat.skein.data.AppUpdate.decide] therefore refuses it explicitly before
 * comparing anything, and a test pins that.
 */
const val UNKNOWN_BUILD_NUMBER = 0L

/**
 * The defaulted [Platform.callMedia]: opening a session on a platform with no WebRTC fails
 * loudly.
 */
object UnavailableCallMedia : chat.skein.call.CallMediaPlatform {
    override fun open(
        ice: chat.skein.call.CallMediaPlatform.IceConfig,
        video: Boolean,
        onLocalIce: (String) -> Unit,
        onMediaFailed: () -> Unit,
    ): chat.skein.call.CallMediaPlatform.Session = throw UnsupportedOperationException("no call media on this platform")
}

/** Scanning one machine-readable code, and nothing else. */
fun interface CodeScanner {
    /**
     * The scanned payload, or `null` when the user dismissed the scanner, when scanning
     * failed, or when this platform has no scanner at all. All three are the same answer to
     * the caller — nothing was scanned — and none of them is an error to report.
     */
    suspend fun scan(): String?
}

/**
 * The no-scanner platform. See [Platform.codeScanner] for why this is an answer and not a gap.
 */
object UnavailableCodeScanner : CodeScanner {
    override suspend fun scan(): String? = null
}

/**
 * Turning one string into one QR.
 *
 * A `fun interface` for [CodeScanner]'s reason — one method, trivially fake-able — and it
 * takes the payload already built, judging nothing about it. What a profile QR encodes is
 * `chat.skein.format.ProfileLinks`' business and is decided once, for both clients, there.
 *
 * Synchronous because it is arithmetic over a forty-byte string: the encode is sub-millisecond
 * at this payload size, so a suspend function would buy a dispatch and nothing else.
 */
fun interface QrEncoder {
    /**
     * The code as a square bitmap [sizePx] pixels on a side, or `null` when this platform has
     * no encoder — and also when the payload cannot be encoded at all. Both are the same
     * answer to the caller: there is no picture to show, and the link beside it is still
     * copyable, so neither is an error worth a message.
     */
    fun encode(text: String, sizePx: Int): androidx.compose.ui.graphics.ImageBitmap?
}

/** The no-encoder platform — the JVM target and every test. See [Platform.qr]. */
object UnavailableQrEncoder : QrEncoder {
    override fun encode(text: String, sizePx: Int): androidx.compose.ui.graphics.ImageBitmap? = null
}

/**
 * The device's own authentication, for chat lock.
 *
 * [available] is asked before offering the affordance, because "no credential enrolled" is a
 * state the user can fix and must therefore be told about, not a silent absence. [authenticate]
 * returns a plain boolean: a dismissal, a failed fingerprint, a hardware error and an
 * unavailable platform are all the same answer to the caller — the user did not prove they may
 * see this — and none of them is an error to report.
 */
interface DeviceAuth {
    val available: Boolean

    suspend fun authenticate(): Boolean
}

/** The no-credential platform. See [Platform.deviceAuth] for why this is an answer. */
object UnavailableDeviceAuth : DeviceAuth {
    override val available: Boolean = false

    override suspend fun authenticate(): Boolean = false
}

/**
 * `Validated` — not merely `Connected` — is what an immediate-retry trigger keys on. A captive
 * portal reports connectivity and answers every request with a login page.
 */
sealed interface NetworkStatus {
    data object Offline : NetworkStatus

    data object Connected : NetworkStatus

    data object Validated : NetworkStatus
}

/** A loss is Offline only once no network has come in its place within [graceMs]. */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<NetworkStatus>.offlineAfterGrace(graceMs: Long = OFFLINE_GRACE_MS): Flow<NetworkStatus> = transformLatest { status ->
    if (status == NetworkStatus.Offline) delay(graceMs)
    emit(status)
}

/** How long a lost default network may take to be replaced before the app is Offline. */
const val OFFLINE_GRACE_MS = 1_500L

/** Reboot survival. Android: WorkManager unique work, KEEP, `NetworkType.CONNECTED`. */
interface OutboxScheduler {
    fun ensureScheduled()

    fun cancel()
}

/**
 * Deliberately ours rather than `kotlin.time.Clock`: the only thing the spine needs is "epoch
 * millis now", and a one-method interface is trivially fake-able from a test.
 */
fun interface Clock {
    fun nowMillis(): Long
}

/** PBKDF2, and nothing else. */
interface AppLockHasher {
    /** A fresh [AppLockConstants.SALT_BYTES]-byte salt from a CSPRNG. */
    fun newSalt(): ByteArray

    /** `PBKDF2WithHmacSHA1(pin, salt, iterations, AppLockConstants.DERIVED_KEY_BITS)`. */
    fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean

    /**
     * CSPRNG bytes, for the unguessable filler hash that occupies the decoy slot when no decoy
     * PIN is set.
     */
    fun randomBytes(count: Int): ByteArray
}

/** The no-KDF platform. */
object UnavailableAppLockHasher : AppLockHasher {
    override fun newSalt(): ByteArray = ByteArray(0)
    override fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray = ByteArray(0)
    override fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = false
    override fun randomBytes(count: Int): ByteArray = ByteArray(0)
}

/**
 * What the App lock page's fingerprint row renders from: both are facts about the HANDSET,
 * identical in the real and the decoy session.
 */
enum class AppLockBiometricAvailability {
    /**
     * No Class-3 (`BIOMETRIC_STRONG`) hardware at all — the row is omitted; nothing the owner
     * does can make it true.
     */
    NoHardware,

    /**
     * Class-3 hardware exists but nothing is enrolled — the row renders disabled with
     * `app_lock_fingerprint_unavailable`, a state the owner CAN fix.
     */
    NoneSaved,

    /** Ready to enrol or to authenticate. */
    Ready,
}

/**
 * [AppLockBiometric.probe]'s answer — a fact about the Keystore key, checked before any
 * prompt.
 */
enum class AppLockBiometricProbeResult {
    /**
     * The key still opens: the saved fingerprints have not changed since
     * [AppLockBiometric.enable].
     */
    Ok,

    /**
     * `KeyPermanentlyInvalidatedException`, or the key is simply missing — a fingerprint was
     * added, every one was removed, or the screen lock was turned off. The caller turns
     * fingerprint unlock off and deletes the key.
     */
    Invalidated,
}

/** [AppLockBiometric.authenticate]'s answer. */
enum class AppLockBiometricResult {
    /** The Keystore key's `CryptoObject` was used successfully. */
    Matched,

    /**
     * Every `onAuthenticationError`: a dismissal, "Use PIN", a timeout, the app leaving the
     * foreground, and the system's own fingerprint lockout
     * (`ERROR_LOCKOUT`/`ERROR_LOCKOUT_PERMANENT`) are ALL this one outcome.
     */
    Cancelled,

    /**
     * [AppLockBiometricProbeResult.Invalidated], discovered mid-`authenticate()` rather than
     * by an earlier [AppLockBiometric.probe].
     */
    Invalidated,

    /**
     * No live host to prompt from (an Activity not yet attached, or already detached), or
     * fingerprint unlock is off. The caller's answer is identical to [Cancelled] in every way
     * that reaches the screen; this is a separate case only so a test can tell "nothing was
     * even asked" from "the system said no".
     */
    Unavailable,
}

interface AppLockBiometric {
    val availability: AppLockBiometricAvailability

    /**
     * Creates the Keystore key (if needed) and runs one system prompt to confirm it. Called
     * only once a PIN is already armed, from either session's App lock page, behind that page's
     * own re-authentication.
     */
    suspend fun enable(): Boolean

    /**
     * A `Cipher.init` against the key, with no prompt — whether the key still opens, checked
     * before every lock-screen appearance and every App lock page open.
     */
    suspend fun probe(): AppLockBiometricProbeResult

    /**
     * Runs the system prompt. Deliberately carries no argument naming which session it is
     * "for": Android cannot tell fingers apart, and the caller decides what a
     * [AppLockBiometricResult.Matched] means by reading its own state (`al_bio`), never by
     * passing this seam anything to remember.
     */
    suspend fun authenticate(): AppLockBiometricResult

    /**
     * Dismisses an in-flight prompt without resuming it as a match — the trusted-excursion and
     * relock-race cancellation path. A no-op with nothing in flight.
     */
    fun cancel()

    /**
     * Deletes the Keystore key. Idempotent — called by turning fingerprint unlock off, turning
     * the whole lock off, "Forgot PIN?", and [AppLockBiometricProbeResult.Invalidated].
     */
    fun disable()
}

/** The no-biometric platform. See [Platform.appLockBiometric]. */
object UnavailableAppLockBiometric : AppLockBiometric {
    override val availability: AppLockBiometricAvailability = AppLockBiometricAvailability.NoHardware
    override suspend fun enable(): Boolean = false
    override suspend fun probe(): AppLockBiometricProbeResult = AppLockBiometricProbeResult.Invalidated
    override suspend fun authenticate(): AppLockBiometricResult = AppLockBiometricResult.Unavailable
    override fun cancel() = Unit
    override fun disable() = Unit
}

/**
 * Time the person holding the phone cannot rewind by changing the system clock — deliberately
 * separate from [Clock], which is wall-clock and is exactly what a lockout or a relock timeout
 * must not trust. Modelled on Android's own two primitives rather than invented:
 * `SystemClock.elapsedRealtime()` and `Settings.Global.BOOT_COUNT` (API 24, so it exists on the
 * whole minSdk range).
 */
interface MonotonicClock {
    /**
     * Milliseconds since this boot — NEVER wall-clock, and never adjustable from outside the
     * kernel.
     */
    fun elapsedRealtimeMillis(): Long

    /**
     * `Settings.Global.BOOT_COUNT` on Android: increments across every reboot. The JVM/test
     * default answers a constant, because nothing on the JVM target ever reboots mid-test —
     * [chat.skein.platform.FakeMonotonicClock] makes it settable for the tests that need to
     * simulate one.
     */
    fun bootCount(): Int
}

/**
 * The JVM-target default: real and monotonic everywhere Kotlin runs, via
 * [kotlin.time.TimeSource.Monotonic], but [bootCount] is always 0 — "this platform never sees
 * a reboot", the honest answer for the JVM target, which [Platform.monotonicClock]'s docblock
 * explains. `AndroidPlatform` overrides both with the real Android primitives.
 */
object ProcessMonotonicClock : MonotonicClock {
    private val start = kotlin.time.TimeSource.Monotonic.markNow()

    override fun elapsedRealtimeMillis(): Long = start.elapsedNow().inWholeMilliseconds

    override fun bootCount(): Int = 0
}

/**
 * The armed-splash marker — a plain interface rather than a `File` wrapper so `:shared`
 * commonMain never touches `java.io` (this file's standing rule, applied to a second API for
 * the same reason it is applied to `javax.crypto`): the marker's only consumer outside
 * `AppLockRepository` is `MainActivity`'s `setKeepOnScreenCondition`, an Android-only,
 * pre-`AppContainer` read that must cost no main-thread SQLite open.
 */
interface AppLockMarker {
    fun exists(): Boolean

    fun write()

    fun remove()
}

/**
 * The default, and the JVM test target's real answer — a marker is exactly "one bit a test can
 * flip and read back", with none of the crash-ordering semantics only a real file gives
 * (Android gets its own file-backed actual). See [Platform.appLockMarker] for why a *default*
 * returning a FRESH instance is still correct: every Platform that ships holds its own
 * instance as a `val`, the same discipline [Platform.outboxScheduler] already establishes.
 */
class InMemoryAppLockMarker : AppLockMarker {
    @Volatile
    private var present = false

    override fun exists(): Boolean = present

    override fun write() {
        present = true
    }

    override fun remove() {
        present = false
    }
}
