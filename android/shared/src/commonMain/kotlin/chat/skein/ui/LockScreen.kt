package chat.skein.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.data.AppLockFingerprintResult
import chat.skein.data.AppLockVerifyResult
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.AppLockBiometricProbeResult
import chat.skein.resources.Res
import chat.skein.resources.app_lock_forgot
import chat.skein.resources.app_lock_forgot_body
import chat.skein.resources.app_lock_forgot_confirm
import chat.skein.resources.app_lock_forgot_prompt
import chat.skein.resources.app_lock_forgot_title
import chat.skein.resources.app_lock_locked_for
import chat.skein.resources.app_lock_locked_minutes
import chat.skein.resources.app_lock_locked_seconds
import chat.skein.resources.app_lock_prompt
import chat.skein.resources.app_lock_use_fingerprint
import chat.skein.resources.app_lock_wrong
import chat.skein.resources.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Everything the overlay draws. No field names a session or a slot: whichever PIN is typed and
 * whichever session a finger opens, the overlay passes through the same values.
 */
data class LockUi(
    /** A PIN is being checked, or has matched and the overlay is about to lift. */
    val busy: Boolean = false,
    /** The generic "Incorrect PIN" line — the only way a wrong entry differs. */
    val wrong: Boolean = false,
    /**
     * A lockout's deadline on the monotonic clock; the field is disabled and the overlay
     * counts down to it.
     */
    val lockedOutUntil: Long? = null,
    /**
     * Offer the finger: fingerprint unlock on, a strong biometric ready, and the key's probe
     * passed — facts about the handset, never which session the finger opens.
     */
    val fingerprint: Boolean = false,
)

/**
 * One-shot instructions to the PIN field, which holds its digits in `remember` and so cannot
 * be reset from state alone. Identical for both PINs and both fingerprint targets.
 */
enum class LockFieldEvent {
    /**
     * An entry did not open the app (wrong, or refused by a lockout): empty the field, so its
     * digits are never resubmitted by the next key press as a new strike.
     */
    Clear,

    Focus,
}

/**
 * "Forgot PIN?"'s typed confirmation: the fixed Latin word, never the username — the lock
 * screen shows no account detail.
 */
internal fun forgotConfirmed(typed: String): Boolean = typed.trim().equals(FORGOT_WORD, ignoreCase = true)

private const val FORGOT_WORD = "RESET"

/**
 * The lock screen's state and its three ways in: the PIN, the finger, and "Forgot PIN?". Held
 * at the root of the composition, one per Activity, and told when the overlay appears
 * ([onShown]), so every appearance probes the key before any prompt.
 */
class LockViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(LockUi())
    val ui: StateFlow<LockUi> = _ui.asStateFlow()

    private val _fieldEvents = MutableSharedFlow<LockFieldEvent>(extraBufferCapacity = FIELD_EVENT_BUFFER)

    /** What the PIN field must do now — see [LockFieldEvent]. */
    val fieldEvents: SharedFlow<LockFieldEvent> = _fieldEvents.asSharedFlow()

    /**
     * The system prompt is showing. A lifecycle stop raised by the prompt itself must not
     * re-arm the auto-open, or "Use PIN" would loop back into the prompt.
     */
    @Volatile
    private var prompting = false

    /** The prompt may open by itself: once per foreground. */
    @Volatile
    private var autoArmed = true

    init {
        viewModelScope.launch {
            container.foregrounded.collect { foreground -> if (!foreground && !prompting) autoArmed = true }
        }
    }

    private fun now(): Long = container.platform.monotonicClock.elapsedRealtimeMillis()

    /**
     * The overlay appeared. A key the phone's saved fingerprints invalidated turns fingerprint
     * unlock off here — `al_bio = reset`, key deleted — and the overlay offers only the PIN
     * field. Also reads a lockout already running, so the countdown shows before anything is
     * typed.
     */
    fun onShown() {
        _ui.value = LockUi()
        viewModelScope.launch {
            val appLock = container.appLock
            val fingerprint = appLock.fingerprintTarget() != null &&
                appLock.biometricAvailability == AppLockBiometricAvailability.Ready &&
                appLock.probeFingerprint() == AppLockBiometricProbeResult.Ok
            val remaining = appLock.lockoutRemainingMillis()
            _ui.update { it.copy(fingerprint = fingerprint, lockedOutUntil = remaining?.let { now() + it }) }
        }
    }

    /**
     * Six digits typed: one [AppContainer.unlock]. A match leaves the overlay busy until it
     * lifts; the entry into the session is the container's.
     */
    fun submit(pin: String) {
        if (_ui.value.busy) return
        _ui.update { it.copy(busy = true, wrong = false) }
        viewModelScope.launch {
            val result = container.unlock(pin)
            if (result is AppLockVerifyResult.Matched) return@launch
            _fieldEvents.tryEmit(LockFieldEvent.Clear)
            // The wrong entry that STARTS a lockout shows it at once: the field disabled with
            // its countdown now, not on the next, refused, entry. Read the same way whichever
            // PIN exists, so it tells nothing.
            val remaining = when (result) {
                is AppLockVerifyResult.LockedOut -> result.remainingMillis
                else -> container.appLock.lockoutRemainingMillis()
            }
            _ui.update {
                it.copy(
                    busy = false,
                    wrong = result == AppLockVerifyResult.Wrong,
                    lockedOutUntil = remaining?.let { now() + it },
                )
            }
        }
    }

    /**
     * The system fingerprint prompt. A match enters the session `al_bio` names through
     * [AppContainer.enterUnlocked] — the PIN's own entry, which acts only from `Locked`, so a
     * late match does nothing. A cancel of any kind (a dismissal, "Use PIN", the system's own
     * fingerprint lockout) leaves the PIN field ready and does not reopen the prompt; an
     * invalidated key turns the finger off. Never touches the PIN lockout.
     */
    fun fingerprint() {
        if (prompting || !_ui.value.fingerprint || container.lockState.value != LockState.Locked) return
        prompting = true
        autoArmed = false
        viewModelScope.launch {
            try {
                when (val result = container.appLock.authenticateFingerprint()) {
                    is AppLockFingerprintResult.Matched -> container.appScope.launch { container.enterUnlocked(result.slot) }

                    AppLockFingerprintResult.Invalidated -> _ui.update { it.copy(fingerprint = false) }

                    // "Use PIN" leaves the PIN field READY.
                    AppLockFingerprintResult.Cancelled, AppLockFingerprintResult.Unavailable -> _fieldEvents.tryEmit(LockFieldEvent.Focus)
                }
            } finally {
                prompting = false
            }
        }
    }

    /**
     * Opens the prompt by itself, at most once per foreground: the overlay calls this once it
     * is drawn and the app is in the foreground.
     */
    fun autoOpen() {
        if (!autoArmed || !_ui.value.fingerprint) return
        fingerprint()
    }

    /**
     * "Forgot PIN?", confirmed: the revoke and the wipe, then the sign-in screen. On the app's
     * scope, because the route change removes this overlay's caller.
     */
    fun forgot() {
        container.appScope.launch { container.forgotPin() }
    }

    /** What is left of the lockout, or `null` once it has run out. */
    fun lockoutRemainingMillis(): Long? = lockoutRemaining(_ui.value.lockedOutUntil, now())
}

/**
 * The PIN field every app-lock surface uses — the lock screen and each App lock page dialog.
 * Six digits on the number pad, masked, and read by TalkBack as a password rather than digit
 * by digit. No learning keyboard, no autocorrect, and opted out of autofill, so no keyboard or
 * password manager offers either PIN later, in front of whoever is watching. The caller holds
 * the digits in `remember`, never `rememberSaveable`.
 */
@Composable
internal fun AppLockPinField(
    value: String,
    onValue: (String) -> Unit,
    label: String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** What TalkBack names the field when it has no visible [label]. */
    description: String? = null,
    /** Why the entry cannot be accepted, shown under it. */
    error: String? = null,
    onDone: () -> Unit = {},
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValue(sixDigits(it)) },
        label = label?.let { text -> { Text(text) } },
        isError = error != null,
        supportingText = error?.let { text -> { Text(text) } },
        singleLine = true,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.NumberPassword,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier.semantics {
            password()
            contentDataType = ContentDataType.None
            description?.let { contentDescription = it }
        },
    )
}

/**
 * The overlay itself. [interactive] is true while the route is `Locked`; the cover also shows
 * for the frame or two after an unlock while the stack is being replaced (`lockCoverShown`),
 * and then it only draws. An opaque [Surface], which also keeps every touch from reaching the
 * host beneath.
 */
@Composable
internal fun AppLockOverlay(vm: LockViewModel, interactive: Boolean, foregrounded: Boolean) {
    val ui by vm.ui.collectAsState()
    // `remember`, never `rememberSaveable`: saved state outlives the process.
    var pin by remember { mutableStateOf("") }
    var forgot by remember { mutableStateOf(false) }
    var remaining by remember { mutableStateOf<Long?>(null) }
    val focus = remember { FocusRequester() }
    val prompt = stringResource(Res.string.app_lock_prompt)

    LaunchedEffect(interactive) {
        if (interactive) {
            pin = ""
            vm.onShown()
        }
    }
    // Opens by itself once drawn and in the foreground — never under the held splash, which
    // covers only `Route.Loading`, when this is not interactive.
    LaunchedEffect(interactive, foregrounded, ui.fingerprint) {
        if (interactive && foregrounded && ui.fingerprint) vm.autoOpen()
    }
    LaunchedEffect(ui.lockedOutUntil) {
        do {
            remaining = vm.lockoutRemainingMillis()
            if (remaining != null) delay(COUNTDOWN_TICK_MS)
        } while (remaining != null)
    }
    // A lockout that runs out gives the field back ready: it lost focus when it was disabled,
    // and nothing else would bring the number pad back.
    LaunchedEffect(remaining == null) {
        if (remaining == null && interactive && !ui.fingerprint) runCatching { focus.requestFocus() }
    }
    // Every entry that does not open the app empties the field; a cancelled fingerprint prompt
    // hands the focus back to it.
    LaunchedEffect(vm) {
        vm.fieldEvents.collect { event ->
            when (event) {
                LockFieldEvent.Clear -> pin = ""
                LockFieldEvent.Focus -> runCatching { focus.requestFocus() }
            }
        }
    }
    // The number pad comes up by itself when there is no finger to offer; with one, the prompt
    // opens instead and the field is one tap away.
    LaunchedEffect(interactive, ui.fingerprint, ui.busy) {
        if (interactive && !ui.busy && !ui.fingerprint) runCatching { focus.requestFocus() }
    }

    // The pane announces itself when it appears on return.
    Surface(Modifier.fillMaxSize().semantics { paneTitle = prompt }, color = MaterialTheme.colorScheme.background) {
        // No imePadding here: SkeinApp applies it once, at the root, around this overlay too.
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 360.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    prompt,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(20.dp))
                AppLockPinField(
                    value = pin,
                    onValue = { digits ->
                        pin = digits
                        if (digits.length == CODE_LENGTH) vm.submit(digits) // auto-submit on the sixth
                    },
                    label = null,
                    description = prompt,
                    enabled = interactive && !ui.busy && remaining == null,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                LockStatusLines(wrong = ui.wrong && remaining == null, remaining = remaining, lockedOutUntil = ui.lockedOutUntil, vm = vm)
                if (ui.fingerprint) {
                    Spacer(Modifier.height(12.dp))
                    IconButton(onClick = vm::fingerprint, enabled = interactive) {
                        Icon(Icons.Filled.Fingerprint, contentDescription = stringResource(Res.string.app_lock_use_fingerprint))
                    }
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { forgot = true }, enabled = interactive) { Text(stringResource(Res.string.app_lock_forgot)) }
            }
        }
    }

    if (forgot) {
        ForgotPinDialog(
            onDismiss = { forgot = false },
            onConfirm = {
                forgot = false
                vm.forgot()
            },
        )
    }
}

/** The generic error and the lockout countdown. */
@Composable
private fun LockStatusLines(wrong: Boolean, remaining: Long?, lockedOutUntil: Long?, vm: LockViewModel) {
    if (wrong) {
        Text(
            stringResource(Res.string.app_lock_wrong),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    remaining?.let {
        // What the lockout was when it started, fixed for its whole run: the announcement.
        val startedWith = remember(lockedOutUntil) { vm.lockoutRemainingMillis() ?: it }
        LockoutCountdown(remaining = it, startedWith = startedWith, modifier = Modifier.padding(top = 8.dp))
    }
}

/**
 * A lockout's live countdown, shown ticking and ANNOUNCED ONCE: the digits change every second
 * on screen, but what TalkBack reads is the lockout's length when it started, as a duration
 * ("Try again in 30 seconds"), in a polite live region — so it is spoken when the lockout
 * starts or steps up, never re-read each second for thirty minutes, and never as a clock time.
 * Used by the lock screen and the App lock page alike.
 */
@Composable
internal fun LockoutCountdown(remaining: Long, startedWith: Long, modifier: Modifier = Modifier) {
    val announcement = lockoutAnnouncement(startedWith)
    Text(
        stringResource(Res.string.app_lock_locked_for, formatDuration(remaining)),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier.clearAndSetSemantics {
            contentDescription = announcement
            liveRegion = LiveRegionMode.Polite
        },
    )
}

/**
 * A lockout's length as words: seconds under a minute, whole minutes (rounded up) from there.
 */
@Composable
private fun lockoutAnnouncement(millis: Long): String {
    val seconds = ((millis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt().coerceAtLeast(1)
    return if (seconds < SECONDS_PER_MINUTE) {
        pluralStringResource(Res.plurals.app_lock_locked_seconds, seconds, seconds)
    } else {
        val minutes = (seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE
        pluralStringResource(Res.plurals.app_lock_locked_minutes, minutes, minutes)
    }
}

/** "Forgot PIN?" : what it does, then the fixed word typed before the button enables. */
@Composable
private fun ForgotPinDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    var typed by remember { mutableStateOf("") }
    val confirmed = forgotConfirmed(typed)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.app_lock_forgot_title)) },
        text = {
            Column {
                Text(stringResource(Res.string.app_lock_forgot_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text(stringResource(Res.string.app_lock_forgot_prompt)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    // Capitals by default: the word is RESET.
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmed) {
                // The warning colour only while it can be pressed: forced on a disabled
                // button, it made "Sign out" look ready when it did nothing.
                Text(
                    stringResource(Res.string.app_lock_forgot_confirm),
                    color = if (confirmed) MaterialTheme.colorScheme.error else Color.Unspecified,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * What covers the host while an armed install has not decided yet: the splash is held over it,
 * and this is what is beneath the splash — an opaque surface with nothing on it, so no frame
 * of real rows can be drawn or read.
 */
@Composable
internal fun LockCover() {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {}
}

private const val COUNTDOWN_TICK_MS = 1_000L
private const val FIELD_EVENT_BUFFER = 4
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60
