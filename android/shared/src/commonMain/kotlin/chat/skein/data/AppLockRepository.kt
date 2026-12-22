package chat.skein.data

import chat.skein.platform.AppLockBiometric
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.AppLockBiometricProbeResult
import chat.skein.platform.AppLockBiometricResult
import chat.skein.platform.AppLockHasher
import chat.skein.platform.AppLockMarker
import chat.skein.platform.MonotonicClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Which secret a PIN or a fingerprint matched. */
enum class AppLockSlot {
    Real,
    Decoy,
    ;

    internal val wireValue: String get() = if (this == Real) "real" else "decoy"
}

/** [AppLockRepository.verify]'s answer. */
sealed interface AppLockVerifyResult {
    data class Matched(val slot: AppLockSlot) : AppLockVerifyResult
    data object Wrong : AppLockVerifyResult
    data class LockedOut(val remainingMillis: Long) : AppLockVerifyResult
}

/**
 * [AppLockRepository.changeReal]/[AppLockRepository.setDecoy]/[AppLockRepository.changeDecoy]'s
 * answer — the same throttle [verify] uses, since every one of them re-authenticates first.
 */
sealed interface AppLockChangeResult {
    data object Success : AppLockChangeResult
    data object CurrentWrong : AppLockChangeResult
    data class LockedOut(val remainingMillis: Long) : AppLockChangeResult

    /** The candidate equals the other slot's PIN. */
    data object Collision : AppLockChangeResult

    /**
     * No lock is armed at all — every one of these methods requires [AppLockRepository.set] to
     * have run first.
     */
    data object NotArmed : AppLockChangeResult
}

/**
 * [AppLockRepository.authenticateFingerprint]'s answer — [AppLockBiometricResult] with
 * [AppLockBiometricResult.Matched] resolved to the session [AppLockSlot] `al_bio` names, never
 * "the session that was open before".
 */
sealed interface AppLockFingerprintResult {
    data class Matched(val slot: AppLockSlot) : AppLockFingerprintResult
    data object Cancelled : AppLockFingerprintResult
    data object Invalidated : AppLockFingerprintResult
    data object Unavailable : AppLockFingerprintResult
}

/**
 * The app lock's storage, hashing and lockout — PIN policy end to end, and nothing about
 * routing, the network spine, or notifications.
 */
@OptIn(ExperimentalEncodingApi::class)
class AppLockRepository(
    private val session: SessionStore,
    private val hasher: AppLockHasher,
    private val biometric: AppLockBiometric,
    private val monotonicClock: MonotonicClock,
    private val marker: AppLockMarker,
    /**
     * The work factor a new lock is armed with. A parameter only so a test can arm a lock "from
     * an older build" and prove the stored count is what [verify] honours.
     */
    private val iterations: Int = ITERATIONS,
) {
    /** Whether a real PIN exists at all — the one fact `AppContainer.chatListOrGate` needs. */
    suspend fun isArmed(): Boolean = session.get(SyncKeys.AL_HASH0) != null

    /**
     * The duress flag, read from the store — never from an in-memory mirror, in
     * [chat.skein.data.ChatLockRepository.isLockedInStore]'s exact shape and for the identical
     * reason: the notifier's commonest caller is an FCM wake in a process that loaded the
     * session and nothing else, where `boot()` — and with it every in-memory flag — never ran.
     * Only the store can answer this question there.
     *
     * Called twice by the notifier on purpose: once on the wake path (skip the work entirely)
     * and again immediately before every `notify()` call, because several suspending database
     * reads sit between the two and a decoy session can open in that window.
     */
    suspend fun isQuietInStore(): Boolean = session.get(SyncKeys.AL_QUIET) != null

    /**
     * The one shape every notification the app posts goes through: a message, a locked chat's
     * neutral one, the group summary, "new device linked".
     *
     * [isQuietInStore] is read first, so a quiet handset does no work at all. [prepare] then
     * does every suspending read and build the post needs and hands back the post itself, or
     * `null` for "post nothing". And the flag is read again immediately before the post runs,
     * because a decoy session can open during [prepare]: a wake that began before the decoy
     * must not post after the decoy's `cancelAll()` and land a real sender's name in the shade.
     * Only the span between that second read and the post itself is left.
     */
    suspend fun postUnlessQuiet(prepare: suspend () -> (() -> Unit)?) {
        if (isQuietInStore()) return
        val post = prepare() ?: return
        if (isQuietInStore()) return
        post()
    }

    /**
     * A fact about the HANDSET, not the session — see [chat.skein.platform.AppLockBiometric
     * .availability]'s own docblock. Exposed here too so callers that already hold an
     * [AppLockRepository] need not also carry `Platform` around.
     */
    val biometricAvailability get() = biometric.availability

    /**
     * Turns the lock ON, fresh. A new salt, a new filler in the decoy slot, and the lockout
     * reset to zero: there is no PRE-EXISTING decoy to preserve, because this is only ever
     * called while [isArmed] is false.
     *
     * The marker is written before the first hash: a crash between this call's writes must
     * never leave hashes present with the marker absent, only the other way around.
     */
    suspend fun set(real: String) {
        val salt = hasher.newSalt()
        val filler = fillerRecord(salt, iterations)
        val slot0 = record(real, salt, iterations)
        marker.write()
        // A fresh lock starts clean: a turn-off cut short by a crash may have left a finger
        // target, the duress flag, or "a second PIN is set" behind, and none of them may carry
        // into a lock whose slot 1 is a new filler. The Keystore key goes with them.
        biometric.disable()
        session.edit(
            put = mapOf(
                SyncKeys.AL_VER to FORMAT_VERSION,
                SyncKeys.AL_SALT to Base64.Default.encode(salt),
                SyncKeys.AL_HASH1 to filler,
                SyncKeys.AL_HASH0 to slot0,
            ),
            remove = listOf(
                SyncKeys.AL_BIO,
                SyncKeys.AL_QUIET,
                SyncKeys.AL_DECOY_SET,
                SyncKeys.AL_FAIL,
                SyncKeys.AL_FAIL_AT,
                SyncKeys.AL_UNTIL,
            ),
        )
    }

    /**
     * Re-authenticated [changeReal], real-session only.
     *
     * Costs one strike, like [changeDecoy] and for its reason: the two pages must behave
     * alike, and a change is where a second-PIN holder could otherwise test guesses for free.
     */
    suspend fun changeReal(current: String, new: String): AppLockChangeResult {
        reauthenticate(current, AppLockSlot.Real)?.let { return it }
        val salt = saltBytes() ?: return AppLockChangeResult.NotArmed
        val real = slot0() ?: return AppLockChangeResult.NotArmed
        val decoy = slot1() ?: return AppLockChangeResult.NotArmed
        recordWrongAttempt()
        val newRecord = record(new, salt, real.iterations)
        if (collides(new, salt, decoy)) return AppLockChangeResult.Collision
        session.put(SyncKeys.AL_HASH0, newRecord)
        return AppLockChangeResult.Success
    }

    /** Sets the second PIN, real-session only — shown only once a real PIN exists. */
    suspend fun setDecoy(decoy: String): AppLockChangeResult {
        val salt = saltBytes() ?: return AppLockChangeResult.NotArmed
        val real = slot0() ?: return AppLockChangeResult.NotArmed
        if (collides(decoy, salt, real)) return AppLockChangeResult.Collision
        session.put(SyncKeys.AL_HASH1, record(decoy, salt, real.iterations))
        session.put(SyncKeys.AL_DECOY_SET, "1")
        return AppLockChangeResult.Success
    }

    suspend fun hasDecoy(): Boolean = session.get(SyncKeys.AL_DECOY_SET) != null

    /**
     * The decoy session's own "change app lock PIN". Re-authenticated against slot 1, like
     * [changeReal] is against slot 0 — but a candidate that collides with the real PIN is
     * reported exactly as [AppLockChangeResult.Success] and written nowhere, never
     * [AppLockChangeResult.Collision]. A refusal there would tell whoever is dictating PINs
     * into this page two things a coercer must never learn: that a second slot exists at all,
     * and what it is.
     */
    suspend fun changeDecoy(current: String, new: String): AppLockChangeResult {
        reauthenticate(current, AppLockSlot.Decoy)?.let { return it }
        val salt = saltBytes() ?: return AppLockChangeResult.NotArmed
        val real = slot0() ?: return AppLockChangeResult.NotArmed
        val existing = session.get(SyncKeys.AL_HASH1) ?: return AppLockChangeResult.NotArmed
        recordWrongAttempt()
        val newRecord = record(new, salt, real.iterations)
        val collision = collides(new, salt, real)
        session.put(SyncKeys.AL_HASH1, if (collision) existing else newRecord)
        return AppLockChangeResult.Success
    }

    /**
     * Writes a fresh filler over the decoy slot, real-session only. If a fingerprint opens the
     * decoy (`al_bio == decoy`), turns fingerprint unlock off for the handset rather than
     * silently moving it to the real chats.
     */
    suspend fun removeDecoy() {
        val salt = saltBytes() ?: return
        val real = slot0() ?: return
        session.put(SyncKeys.AL_HASH1, fillerRecord(salt, real.iterations))
        session.remove(SyncKeys.AL_DECOY_SET)
        if (session.get(SyncKeys.AL_BIO) == AppLockSlot.Decoy.wireValue) {
            session.remove(SyncKeys.AL_BIO)
            biometric.disable()
        }
    }

    /**
     * Turns the lock off entirely: every account `al_*` key, the Keystore key, and the marker —
     * removed after the last hash is gone. Handset-scoped keys
     * ([SyncKeys.AL_AFTER]/[SyncKeys.AL_FAIL]/[SyncKeys.AL_FAIL_AT]/[SyncKeys.AL_UNTIL]) are
     * deliberately untouched: only [set] resets the lockout.
     */
    suspend fun turnOff() {
        // One transaction: no instant, and no crash, leaves the real hash gone with the duress
        // flag or a finger target still standing. The key and the marker follow it.
        session.edit(
            remove = listOf(
                SyncKeys.AL_HASH0,
                SyncKeys.AL_HASH1,
                SyncKeys.AL_SALT,
                SyncKeys.AL_VER,
                SyncKeys.AL_QUIET,
                SyncKeys.AL_BIO,
                SyncKeys.AL_DECOY_SET,
            ),
        )
        biometric.disable()
        marker.remove()
    }

    /** The one function both the lock screen AND every in-app re-authentication call. */
    suspend fun verify(entered: String, expectedSlot: AppLockSlot? = null): AppLockVerifyResult {
        if (session.get(SyncKeys.AL_SALT) == null) return AppLockVerifyResult.Wrong
        val remaining = currentLockout()
        if (remaining != null) return AppLockVerifyResult.LockedOut(remaining)

        val salt = saltBytes() ?: return AppLockVerifyResult.Wrong
        val hash0 = slot0() ?: return AppLockVerifyResult.Wrong
        val hash1 = slot1() ?: return AppLockVerifyResult.Wrong

        val dk = derive(entered, salt, hash0.iterations)
        val matchesReal = hasher.constantTimeEquals(dk, hash0.bytes)
        val matchesDecoy = hasher.constantTimeEquals(dk, hash1.bytes)

        val matchedSlot = when {
            matchesReal -> AppLockSlot.Real
            matchesDecoy -> AppLockSlot.Decoy
            else -> null
        }

        if (matchedSlot != null && (expectedSlot == null || expectedSlot == matchedSlot)) {
            return AppLockVerifyResult.Matched(matchedSlot)
        }

        recordWrongAttempt()
        return AppLockVerifyResult.Wrong
    }

    /**
     * The lock screen's countdown on appearing: what is left of a lockout, or `null` when an
     * entry would not be refused. The same computation [verify] refuses by.
     */
    suspend fun lockoutRemainingMillis(): Long? = currentLockout()

    /**
     * [set]'s complement for the duress flag: the lock-screen unlock and the fingerprint match
     * both end here, through `AppContainer.unlock()`. Real clears `al_quiet`; decoy sets it —
     * synchronously, first, before anything else the caller does.
     */
    suspend fun enter(slot: AppLockSlot) {
        when (slot) {
            AppLockSlot.Real -> session.remove(SyncKeys.AL_QUIET)
            AppLockSlot.Decoy -> session.put(SyncKeys.AL_QUIET, "1")
        }
    }

    /**
     * `al_bio`, typed. `null` covers BOTH "off" and "reset" — a caller that needs to tell them
     * apart reads the raw value itself; every consumer so far treats them alike (no session to
     * enter).
     */
    suspend fun fingerprintTarget(): AppLockSlot? = when (session.get(SyncKeys.AL_BIO)) {
        AppLockSlot.Real.wireValue -> AppLockSlot.Real
        AppLockSlot.Decoy.wireValue -> AppLockSlot.Decoy
        else -> null
    }

    /**
     * `true` iff `al_bio == "reset"` — the App lock page's own reset line, distinct from
     * [fingerprintTarget] returning `null` for a plain "never turned on".
     */
    suspend fun fingerprintWasReset(): Boolean = session.get(SyncKeys.AL_BIO) == "reset"

    /**
     * Turned on from the App lock page, behind its own re-authentication (not this class's job
     * — the caller already ran [verify]). Requires a PIN to exist at all.
     */
    suspend fun enableFingerprint(target: AppLockSlot): Boolean {
        if (!isArmed()) return false
        if (biometric.availability != AppLockBiometricAvailability.Ready) return false
        if (!biometric.enable()) return false
        session.put(SyncKeys.AL_BIO, target.wireValue)
        return true
    }

    suspend fun disableFingerprint() {
        session.remove(SyncKeys.AL_BIO)
        biometric.disable()
    }

    /**
     * Run each time the lock screen appears and each time the App lock page opens, in either
     * session. `null` fingerprint state probes nothing — there is nothing to check.
     */
    suspend fun probeFingerprint(): AppLockBiometricProbeResult {
        if (fingerprintTarget() == null) return AppLockBiometricProbeResult.Invalidated
        val result = biometric.probe()
        if (result == AppLockBiometricProbeResult.Invalidated) markFingerprintInvalidated()
        return result
    }

    /** The lock screen's fingerprint button. */
    suspend fun authenticateFingerprint(): AppLockFingerprintResult {
        val target = fingerprintTarget() ?: return AppLockFingerprintResult.Unavailable
        return when (val result = biometric.authenticate()) {
            AppLockBiometricResult.Matched -> AppLockFingerprintResult.Matched(target)

            AppLockBiometricResult.Cancelled -> AppLockFingerprintResult.Cancelled

            AppLockBiometricResult.Invalidated -> {
                markFingerprintInvalidated()
                AppLockFingerprintResult.Invalidated
            }

            AppLockBiometricResult.Unavailable -> AppLockFingerprintResult.Unavailable
        }
    }

    /**
     * The "Fingerprint opens" row: retargets an ALREADY-on fingerprint with no fresh Keystore
     * key and no fresh touch of the sensor — the owner is choosing which session `al_bio`
     * names, not proving a new finger.
     */
    suspend fun setFingerprintTarget(target: AppLockSlot) {
        if (fingerprintTarget() == null) return
        session.put(SyncKeys.AL_BIO, target.wireValue)
    }

    private suspend fun markFingerprintInvalidated() {
        session.put(SyncKeys.AL_BIO, "reset")
        biometric.disable()
    }

    suspend fun relockTimeoutMillis(): Long = when (session.get(SyncKeys.AL_AFTER)) {
        "1m" -> RELOCK_1_MIN_MS
        "5m" -> RELOCK_5_MIN_MS
        else -> 0L
    }

    /**
     * `raw` is `"1m"`/`"5m"`/`null` (Immediately, the default — absent-is-off, [SessionStore
     * .remove]'s own rule).
     */
    suspend fun setRelockTimeout(raw: String?) {
        if (raw == null) session.remove(SyncKeys.AL_AFTER) else session.put(SyncKeys.AL_AFTER, raw)
    }

    // --- internals ----------------------------------------------------------------------

    private suspend fun reauthenticate(current: String, slot: AppLockSlot): AppLockChangeResult? =
        when (val result = verify(current, slot)) {
            is AppLockVerifyResult.LockedOut -> AppLockChangeResult.LockedOut(result.remainingMillis)
            AppLockVerifyResult.Wrong -> AppLockChangeResult.CurrentWrong
            is AppLockVerifyResult.Matched -> null
        }

    private suspend fun collides(candidate: String, salt: ByteArray, other: SlotRecord): Boolean =
        hasher.constantTimeEquals(derive(candidate, salt, other.iterations), other.bytes)

    /** PBKDF2, off the caller's thread. */
    private suspend fun derive(pin: String, salt: ByteArray, work: Int): ByteArray =
        withContext(Dispatchers.Default) { hasher.derive(pin, salt, work) }

    private suspend fun saltBytes(): ByteArray? =
        session.get(SyncKeys.AL_SALT)?.let { runCatching { Base64.Default.decode(it) }.getOrNull() }

    private suspend fun slot0(): SlotRecord? = SlotRecord.decode(session.get(SyncKeys.AL_HASH0))

    private suspend fun slot1(): SlotRecord? = SlotRecord.decode(session.get(SyncKeys.AL_HASH1))

    /**
     * One slot's record, `v1$<iter>$<b64 dk>`. [work] is the count already stored in slot 0 for
     * every write after [set]: both slots must share one count, because [verify] runs one
     * derivation and compares it with both — a slot written at a newer default than the one
     * beside it could never match.
     */
    private suspend fun record(pin: String, salt: ByteArray, work: Int): String {
        val dk = derive(pin, salt, work)
        return RECORD_VERSION + RECORD_SEPARATOR + work + RECORD_SEPARATOR + Base64.Default.encode(dk)
    }

    private suspend fun fillerRecord(salt: ByteArray, work: Int): String {
        val randomPassword = Base64.Default.encode(hasher.randomBytes(FILLER_RANDOM_BYTES))
        return record(randomPassword, salt, work)
    }

    private fun now(): BootMark = BootMark(monotonicClock.bootCount(), monotonicClock.elapsedRealtimeMillis())

    private suspend fun currentLockout(): Long? {
        val nowMark = now()
        val storedFail = session.get(SyncKeys.AL_FAIL)?.toIntOrNull() ?: 0
        if (storedFail == 0) return null

        var failAt = BootMark.decode(session.get(SyncKeys.AL_FAIL_AT))
        if (failAt == null || !nowMark.continues(failAt)) {
            // A reboot since the count last changed (or a reference that cannot be read): the
            // leak restarts from this boot. Written back so it actually runs from here, rather
            // than being recomputed as "a different boot, forgive nothing" on every read until
            // the next wrong entry.
            failAt = nowMark
            session.put(SyncKeys.AL_FAIL_AT, nowMark.encode())
        }
        val forgiven = ((nowMark.elapsedMillis - failAt.elapsedMillis) / LEAK_INTERVAL_MS).toInt()
        val decayedFail = (storedFail - forgiven).coerceAtLeast(0)

        if (decayedFail != storedFail) {
            if (decayedFail == 0) {
                session.remove(SyncKeys.AL_FAIL)
                session.remove(SyncKeys.AL_FAIL_AT)
                session.remove(SyncKeys.AL_UNTIL)
                return null
            }
            session.put(SyncKeys.AL_FAIL, decayedFail.toString())
            // Advance the reference point by exactly what was forgiven, keeping the remainder
            // — a leaky bucket, not a clock that restarts on every read.
            val advanced = BootMark(nowMark.boot, failAt.elapsedMillis + forgiven.toLong() * LEAK_INTERVAL_MS)
            session.put(SyncKeys.AL_FAIL_AT, advanced.encode())
        }

        if (decayedFail < LOCKOUT_THRESHOLD) {
            if (session.get(SyncKeys.AL_UNTIL) != null) session.remove(SyncKeys.AL_UNTIL)
            return null
        }

        val stepIndex = (decayedFail - LOCKOUT_THRESHOLD).coerceAtMost(LOCKOUT_STEPS_MS.size - 1)
        val duration = LOCKOUT_STEPS_MS[stepIndex]
        val until = BootMark.decode(session.get(SyncKeys.AL_UNTIL))
        val remaining = if (until != null && until.boot == nowMark.boot) until.elapsedMillis - nowMark.elapsedMillis else null

        return when {
            remaining != null && remaining in 1..duration -> remaining

            until != null && (until.boot != nowMark.boot || (remaining != null && remaining > duration)) -> {
                // A reboot happened since the deadline was set — counted, or (a phone whose
                // BOOT_COUNT cannot be read) seen as a deadline further away than its own step,
                // which only an elapsed clock that restarted can produce.
                val fresh = BootMark(nowMark.boot, nowMark.elapsedMillis + duration)
                session.put(SyncKeys.AL_UNTIL, fresh.encode())
                duration
            }

            else -> null // the wait genuinely elapsed within this boot
        }
    }

    /**
     * One strike. The leak's reference point is kept when it belongs to this boot:
     * [currentLockout] has just advanced it by whatever it forgave, and overwriting it with
     * "now" would throw the partial interval away, so a typo every three hours would climb by
     * one each time instead of leaking. Only a count starting from nothing, or a reference from
     * an earlier boot, starts the leak at this moment.
     */
    private suspend fun recordWrongAttempt() {
        val nowMark = now()
        val storedFail = session.get(SyncKeys.AL_FAIL)?.toIntOrNull() ?: 0
        val next = storedFail + 1
        session.put(SyncKeys.AL_FAIL, next.toString())
        val failAt = BootMark.decode(session.get(SyncKeys.AL_FAIL_AT))
        if (storedFail == 0 || failAt == null || !nowMark.continues(failAt)) {
            session.put(SyncKeys.AL_FAIL_AT, nowMark.encode())
        }
        if (next >= LOCKOUT_THRESHOLD) {
            val stepIndex = (next - LOCKOUT_THRESHOLD).coerceAtMost(LOCKOUT_STEPS_MS.size - 1)
            val until = BootMark(nowMark.boot, nowMark.elapsedMillis + LOCKOUT_STEPS_MS[stepIndex])
            session.put(SyncKeys.AL_UNTIL, until.encode())
        }
    }

    /**
     * `<bootCount>:<elapsedRealtimeMillis>` — the one shape [SyncKeys.AL_FAIL_AT] and
     * [SyncKeys.AL_UNTIL] both use, so a reboot is detectable from the string alone.
     */
    private data class BootMark(val boot: Int, val elapsedMillis: Long) {
        fun encode(): String = "$boot:$elapsedMillis"

        /**
         * Whether [earlier] was taken on this same run of the elapsed clock: the same boot,
         * and not in its future — an elapsed clock that went backwards restarted, whatever an
         * unreadable BOOT_COUNT says.
         */
        fun continues(earlier: BootMark): Boolean = earlier.boot == boot && earlier.elapsedMillis <= elapsedMillis

        companion object {
            fun decode(raw: String?): BootMark? {
                if (raw == null) return null
                val sep = raw.indexOf(':')
                if (sep < 0) return null
                val boot = raw.substring(0, sep).toIntOrNull() ?: return null
                val elapsed = raw.substring(sep + 1).toLongOrNull() ?: return null
                return BootMark(boot, elapsed)
            }
        }
    }

    /**
     * One hash slot's record: `v1$<iterations>$<base64 derived key>`. The leading tag names
     * the derivation, so a later one can be told apart per slot; anything else decodes to
     * `null`, which [verify] answers as a wrong entry.
     */
    private data class SlotRecord(val iterations: Int, val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is SlotRecord && iterations == other.iterations && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = iterations * 31 + bytes.contentHashCode()

        companion object {
            fun decode(raw: String?): SlotRecord? {
                val parts = raw?.split(RECORD_SEPARATOR) ?: return null
                if (parts.size != RECORD_FIELDS || parts[0] != RECORD_VERSION) return null
                val iterations = parts[1].toIntOrNull() ?: return null
                val bytes = runCatching { Base64.Default.decode(parts[2]) }.getOrNull() ?: return null
                return SlotRecord(iterations, bytes)
            }
        }
    }

    private companion object {
        const val FORMAT_VERSION = "1"
        const val RECORD_VERSION = "v1"
        const val RECORD_SEPARATOR = '$'
        const val RECORD_FIELDS = 3

        const val ITERATIONS = 120_000
        const val FILLER_RANDOM_BYTES = 32

        const val LOCKOUT_THRESHOLD = 5

        val LOCKOUT_STEPS_MS = longArrayOf(30_000L, 60_000L, 300_000L, 900_000L, 1_800_000L)

        const val LEAK_INTERVAL_MS = 4 * 60 * 60 * 1000L

        const val RELOCK_1_MIN_MS = 60_000L
        const val RELOCK_5_MIN_MS = 300_000L
    }
}
