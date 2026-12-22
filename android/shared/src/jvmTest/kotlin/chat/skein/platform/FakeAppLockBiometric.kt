package chat.skein.platform

import kotlinx.coroutines.CompletableDeferred

/**
 * A fully scriptable [AppLockBiometric] — the fingerprint-side analogue of [TestPlatform]'s
 * `handler`: every call is driven by a field a test sets first, and every call is COUNTED, so a
 * test can assert not only what an outcome was but whether a surface reached for the prompt at
 * all.
 */
class FakeAppLockBiometric(availability: AppLockBiometricAvailability = AppLockBiometricAvailability.Ready) : AppLockBiometric {
    override var availability: AppLockBiometricAvailability = availability

    /**
     * What [authenticate] answers the NEXT time it is called, consumed on read like a queued
     * system response. Defaults to [AppLockBiometricResult.Matched] once a key exists, which
     * is what makes the common "enable, then a matching touch" test path need no setup at all.
     */
    var nextResult: AppLockBiometricResult? = null

    private var key = false

    var enableCalls = 0
        private set
    var probeCalls = 0
        private set
    var authenticateCalls = 0
        private set
    var cancelCalls = 0
        private set
    var disableCalls = 0
        private set

    override suspend fun enable(): Boolean {
        enableCalls += 1
        if (availability != AppLockBiometricAvailability.Ready) return false
        key = true
        return true
    }

    /**
     * When set, [probe] waits on this before it answers: the slow Keystore of a loaded phone,
     * holding a re-read open for as long as a test needs to look at it.
     */
    @Volatile
    var probeGate: CompletableDeferred<Unit>? = null

    override suspend fun probe(): AppLockBiometricProbeResult {
        probeCalls += 1
        probeGate?.await()
        return if (key) AppLockBiometricProbeResult.Ok else AppLockBiometricProbeResult.Invalidated
    }

    /**
     * When set, [authenticate] waits on this — a prompt left open — until the test completes
     * it or [cancel] answers it [AppLockBiometricResult.Cancelled], as the system prompt does.
     */
    @Volatile
    var hold: CompletableDeferred<AppLockBiometricResult>? = null

    override suspend fun authenticate(): AppLockBiometricResult {
        authenticateCalls += 1
        if (!key) return AppLockBiometricResult.Unavailable
        hold?.let { return it.await() }
        return nextResult ?: AppLockBiometricResult.Matched
    }

    override fun cancel() {
        cancelCalls += 1
        hold?.complete(AppLockBiometricResult.Cancelled)
    }

    override fun disable() {
        disableCalls += 1
        key = false
    }

    /**
     * Simulates Android invalidating the key: a fingerprint added, every one removed, or the
     * screen lock turned off. The key is gone; [probe] and [authenticate] both see it.
     */
    fun invalidate() {
        key = false
    }

    fun keyExists(): Boolean = key
}
