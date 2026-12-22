package chat.skein.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.skein.data.AppLockSlot
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentState
import chat.skein.data.PresenceVisibility
import chat.skein.data.SearchRepository
import chat.skein.data.UpdateState
import chat.skein.data.inviteCodeFrom
import chat.skein.data.inviteLinkFor
import chat.skein.data.matchesAccountConfirmation
import chat.skein.db.AllBlocks
import chat.skein.db.ChatList
import chat.skein.db.Folder
import chat.skein.format.Markdown
import chat.skein.format.ProfileLinks
import chat.skein.media.BlurHash
import chat.skein.net.InvitePreview
import chat.skein.net.WireDevice
import chat.skein.net.WireStory
import chat.skein.net.WireStoryViewer
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.MuteChoice
import chat.skein.platform.PickedMedia
import chat.skein.platform.SilenceDurations
import chat.skein.platform.muteUntil
import chat.skein.resources.*
import chat.skein.resources.Res
import chat.skein.search.SearchPicker
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.network.ktor3.KtorNetworkFetcherFactory
import io.ktor.client.HttpClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import okio.Path.Companion.toPath
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Clock
import kotlin.time.Instant

// `BackHandler` is `@ExperimentalComposeUiApi`. Compose Multiplatform's own recommended
// replacement, `NavigationEventHandler`, is a lower-level dispatcher API with no drop-in
// `enabled`/`onBack` shape — adopting it would be a rewrite of this screen's whole
// back-handling story for a warning suppression, not a fix.
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AuthScreen(vm: AuthViewModel, pushToken: String?, policyUrl: String = "") {
    val ui by vm.ui.collectAsState()
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }

    /*
     * The system Back gesture/button, on the Code and Pin steps only. Without this, Back on
     * either step does whatever the host activity's default is — normally finishing the
     * activity, since `AuthScreen` sits at the bottom of the nav graph with nothing behind it —
     * which is the same dead end `PinStep`'s own "Change email" link (added alongside this)
     * exists to fix for a tap; Back is the other way a user reaches for an exit, and it
     * deserves the same one. Disabled everywhere else: Email has nothing to go back to, and
     * Profile is one call from being signed in, where an accidental Back mid-signup dropping
     * the typed name is worse than Back doing nothing.
     */
    BackHandler(enabled = ui.step == AuthStep.Code || ui.step == AuthStep.Pin) {
        code = ""
        pin = ""
        vm.backToEmail()
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(Res.string.app_name),
            style = MaterialTheme.typography.headlineLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            when (ui.step) {
                AuthStep.Email -> stringResource(Res.string.auth_tagline_email)
                AuthStep.Code -> stringResource(Res.string.auth_tagline_code)
                AuthStep.Pin -> stringResource(Res.string.auth_tagline_pin)
                AuthStep.Profile -> stringResource(Res.string.auth_tagline_profile)
            },
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(28.dp))
        when (ui.step) {
            AuthStep.Email -> EmailStep(
                ui = ui,
                email = email,
                onEmailChange = { email = it },
                onSend = { vm.start(email.trim()) },
                policyUrl = policyUrl,
            )

            AuthStep.Code -> CodeStep(
                ui = ui,
                code = code,
                // Digits only, six of them — the same filter [PinStep] gets below, and the
                // whole of the local validation: the disabled button is the rest of it.
                onCodeChange = { code = sixDigits(it) },
                onVerify = { vm.verify(code, pushToken) },
                onResend = {
                    code = ""
                    vm.resend()
                },
                onBack = {
                    code = ""
                    vm.backToEmail()
                },
                nowMillis = vm::nowMillis,
            )

            AuthStep.Pin -> PinStep(
                ui = ui,
                pin = pin,
                onPinChange = { pin = sixDigits(it) },
                onVerify = { vm.verify(ui.pendingCode, pushToken, pin) },
                onBack = {
                    pin = ""
                    vm.backToEmail()
                },
            )

            AuthStep.Profile -> ProfileStep(
                ui = ui,
                username = username,
                onUsernameChange = { username = it },
                displayName = displayName,
                onDisplayNameChange = { displayName = it },
                onFinish = { vm.completeProfile(username.trim(), displayName.trim()) },
            )
        }
        ui.error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        if (ui.busy) {
            Spacer(Modifier.height(14.dp))
            SyncThread(ThreadState.Weaving)
        }
    }
}

internal const val CODE_LENGTH = 6

/**
 * What the emailed code and the PIN will accept: digits only, six of them.
 *
 * A named function rather than the same lambda written twice, and that is not tidiness — it
 * was written twice and then, while `AuthScreen` was being split into per-step composables to
 * get back under detekt`s ceiling, ONE OF THE TWO WAS DROPPED. The code field silently began
 * accepting letters, which the six-character cap then truncated into something the server was
 * always going to refuse. Nothing failed; the rule simply stopped being there.
 *
 * So it is one function with one test. A mechanical edit can still delete a call site, but it
 * can no longer delete half a rule and leave the other half looking correct.
 */
internal fun sixDigits(raw: String): String = raw.filter(Char::isDigit).take(CODE_LENGTH)

/**
 * The address step.
 *
 * Its own composable rather than a `when` arm, on [PinStep]'s rule: `AuthScreen` grew past
 * detekt's `LongMethod` ceiling the moment these steps gained keyboards and ways out, and
 * extracting the arm is what keeps that ceiling meaningful instead of raised.
 *
 * `KeyboardType.Email` and `ImeAction.Go` are the whole of what was missing: there was not one
 * `KeyboardOptions` anywhere in this module, so this field opened a plain QWERTY with no `@`,
 * autocorrect live on an address, and an Enter key that inserted nothing and submitted
 * nothing.
 */
@Composable
private fun ColumnScope.EmailStep(ui: AuthUi, email: String, onEmailChange: (String) -> Unit, onSend: () -> Unit, policyUrl: String) {
    val send = { if (email.isNotBlank() && !ui.busy) onSend() }
    OutlinedTextField(
        email,
        onEmailChange,
        label = { Text(stringResource(Res.string.label_email)) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Email,
            imeAction = ImeAction.Go,
            autoCorrectEnabled = false,
        ),
        keyboardActions = KeyboardActions(onGo = { send() }),
        /*
         * The saved address, offered by the platform rather than retyped. There was no content
         * type on ANY field in this module, so a password manager holding this person's Skein
         * address had no way to know this was the box to put it in.
         */
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.EmailAddress },
    )
    Spacer(Modifier.height(14.dp))
    Button(
        { send() },
        enabled = !ui.busy && email.isNotBlank(),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.action_send_code)) }
    Spacer(Modifier.height(10.dp))
    Text(
        linkedSentence(
            template = stringResource(Res.string.auth_policy_line),
            linkText = stringResource(Res.string.privacy_policy),
            url = policyUrl,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * A sentence carrying one `%1$s` placeholder, with the substituted text turned into a
 * [LinkAnnotation.Url] rather than plain text — [EmailStep]'s policy line and [PolicyNotice]'s
 * update notice both name a policy document this way, sharing one place that resolves the
 * placeholder's position instead of each assuming it sits at a fixed offset a translation is
 * free to move.
 */
private fun linkedSentence(template: String, linkText: String, url: String): AnnotatedString {
    val placeholder = template.indexOf(PLACEHOLDER)
    return buildAnnotatedString {
        if (placeholder < 0) {
            append(template)
            return@buildAnnotatedString
        }
        append(template.substring(0, placeholder))
        val linkStart = length
        append(linkText)
        addLink(LinkAnnotation.Url(url), linkStart, length)
        append(template.substring(placeholder + PLACEHOLDER.length))
    }
}

private const val PLACEHOLDER = "%1\$s"

/**
 * The code step, and the two ways out of it that it did not have.
 *
 * Extracted for [PinStep]'s reason. `NumberPassword` because the field takes six digits and
 * nothing else — the filter in [onCodeChange] already drops everything but digits, so a QWERTY
 * keyboard here was asking for characters the field would silently eat.
 *
 * [CodeStepWaysOut] carries the argument for the resend and the back link, which is the part
 * of this screen that was a dead end rather than merely awkward.
 */
@Composable
private fun ColumnScope.CodeStep(
    ui: AuthUi,
    code: String,
    onCodeChange: (String) -> Unit,
    onVerify: () -> Unit,
    onResend: () -> Unit,
    onBack: () -> Unit,
    nowMillis: () -> Long,
) {
    val submit = { if (code.length == CODE_LENGTH && !ui.busy) onVerify() }
    Text(
        stringResource(Res.string.auth_code_sent_notice, ui.email),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(14.dp))
    OutlinedTextField(
        code,
        onCodeChange,
        label = { Text(stringResource(Res.string.label_code)) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        textStyle = MaterialTheme.typography.headlineMedium.copy(letterSpacing = 8.sp),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.NumberPassword,
            imeAction = ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { submit() }),
        /*
         * NO content type here, deliberately. The nearest Compose offers is
         * `ContentType.SmsOtpCode`, and this code arrives by EMAIL — telling the platform to
         * look for an SMS asks it to offer the wrong thing or nothing at all, and a hint that
         * is untrue is worse than an absent one. There is no emailed-OTP content type.
         */
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(14.dp))
    Button(
        { submit() },
        enabled = !ui.busy && code.length == CODE_LENGTH,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.action_verify)) }
    Spacer(Modifier.height(4.dp))
    CodeStepWaysOut(ui = ui, onResend = onResend, onBack = onBack, nowMillis = nowMillis)
}

/**
 * The profile step, which is where a new account picks the handle everyone will find it by.
 *
 * Extracted for [PinStep]'s reason.
 */
@Composable
private fun ColumnScope.ProfileStep(
    ui: AuthUi,
    username: String,
    onUsernameChange: (String) -> Unit,
    displayName: String,
    onDisplayNameChange: (String) -> Unit,
    onFinish: () -> Unit,
) {
    val finish = {
        if (username.isNotBlank() && displayName.isNotBlank() && !ui.busy) {
            onFinish()
        }
    }
    OutlinedTextField(
        username,
        onUsernameChange,
        label = { Text(stringResource(Res.string.label_username)) },
        /* The rule, before it is enforced rather than after. */
        supportingText = {
            Text(
                stringResource(Res.string.auth_username_rule),
                style = MaterialTheme.typography.bodySmall,
            )
        },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Next,
            autoCorrectEnabled = false,
            capitalization = KeyboardCapitalization.None,
        ),
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.NewUsername },
    )
    Spacer(Modifier.height(10.dp))
    OutlinedTextField(
        displayName,
        onDisplayNameChange,
        label = { Text(stringResource(Res.string.label_display_name)) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { finish() }),
        modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.PersonFullName },
    )
    Spacer(Modifier.height(14.dp))
    Button(
        { finish() },
        enabled = !ui.busy && username.isNotBlank() && displayName.isNotBlank(),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.action_continue)) }
}

@Composable
private fun ColumnScope.CodeStepWaysOut(ui: AuthUi, onResend: () -> Unit, onBack: () -> Unit, nowMillis: () -> Long) {
    /*
     * The remainder is DERIVED from the deadline the ViewModel stored, on a one-second tick —
     * `Elapsed` in `CallScreen.kt` is the same shape for the same reason. The state of record
     * is `AuthUi.resendAtMillis`; this loop only decides how often the label is redrawn, so a
     * backgrounded process that misses ticks comes back with the right number rather than a
     * counter that stopped where it was.
     */
    // Seeded from the clock, not 0: `resendIn(0)` against a live deadline is ~1.7 billion
    // seconds, so a first frame drawn before the effect runs would flash a nonsense number.
    var now by remember { mutableLongStateOf(nowMillis()) }
    LaunchedEffect(ui.resendAtMillis) {
        while (true) {
            now = nowMillis()
            if (ui.resendIn(now) == 0) break
            delay(1_000)
        }
    }
    val remaining = ui.resendIn(now)

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onBack, enabled = !ui.busy) {
            Text(stringResource(Res.string.auth_change_email))
        }
        if (remaining > 0) {
            Text(
                stringResource(Res.string.auth_resend_in, remaining),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            TextButton(onResend, enabled = !ui.busy) {
                Text(stringResource(Res.string.auth_resend))
            }
        }
    }
}

/** The three value screens, paired title to body so the two cannot drift apart. */
private val WELCOME_PAGES = listOf(
    Res.string.welcome_search_title to Res.string.welcome_search_body,
    Res.string.welcome_threads_title to Res.string.welcome_threads_body,
    Res.string.welcome_organise_title to Res.string.welcome_organise_body,
)

/** The introduction: what Skein is, before it asks for an email address. */
@Composable
fun WelcomeScreen(onDone: () -> Unit) {
    val pager = rememberPagerState(pageCount = { WELCOME_PAGES.size })
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == WELCOME_PAGES.lastIndex
    // Scaffold purely for its window insets, which is how every other full-screen surface here
    // gets them (see SettingsPage).
    Scaffold { inset ->
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(inset)
                .padding(horizontal = 28.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Skip keeps its row on the last page, invisible rather than absent. Removing it
            // would lift everything below by the height of a button on the final swipe, which
            // reads as the screen flinching at the exact moment somebody is deciding whether
            // to go on.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onDone, enabled = !last, modifier = Modifier.alpha(if (last) 0f else 1f)) {
                    Text(stringResource(Res.string.welcome_skip))
                }
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) { index ->
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    WelcomeFigure(index)
                    Spacer(Modifier.height(40.dp))
                    Text(
                        stringResource(WELCOME_PAGES[index].first),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                        // `heading()`.
                        modifier = Modifier.semantics { heading() },
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        stringResource(WELCOME_PAGES[index].second),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            // Resolved here, in composable scope — `clearAndSetSemantics`'s own lambda is not
            // one, so `stringResource` cannot be called inside it.
            val pageIndicatorDescription =
                stringResource(Res.string.welcome_page_indicator, pager.currentPage + 1, WELCOME_PAGES.size)
            Row(
                Modifier.fillMaxWidth().padding(bottom = 20.dp)
                    // The dots below carry no semantics of their own — three unlabelled shapes
                    // — so a screen reader had nothing to say about this row at all. One state
                    // description on the row replaces them rather than adding a fourth.
                    .clearAndSetSemantics { stateDescription = pageIndicatorDescription },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WELCOME_PAGES.indices.forEach { index ->
                    val here = index == pager.currentPage
                    Box(
                        Modifier
                            .padding(horizontal = 4.dp)
                            .size(if (here) 8.dp else 6.dp)
                            .clip(CircleShape)
                            .background(if (here) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                    )
                }
            }
            Button(
                { if (last) onDone() else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(if (last) Res.string.welcome_start else Res.string.welcome_next)) }
        }
    }
}

/**
 * The version gate as the user meets it: an opaque surface over everything.
 *
 * `downloadUrl` is null on a Play install — Play is where that user goes, and Play’s own
 * immediate-update flow is started over this by `MainActivity` — and it is null again on any
 * deployment that has stated a floor without saying where its APK lives. Being told to update
 * with no way to do it is the worst version of this screen, so the button is drawn only when
 * there is somewhere to go, and the sentence changes rather than the button going dead.
 */
@Composable
internal fun UpdateBlockedOverlay(downloadUrl: String?) {
    val uriHandler = LocalUriHandler.current
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(Res.string.update_required_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                stringResource(Res.string.update_required_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))
            if (downloadUrl == null) {
                Text(
                    stringResource(Res.string.update_required_no_link),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                Button(
                    { runCatching { uriHandler.openUri(downloadUrl) } },
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(Res.string.update_action)) }
            }
        }
    }
}

/**
 * A raised policy version, shown as a small dismissible line rather than a gate — the whole of
 * what a policy change costs a signed-in user: the chat list stays usable underneath it, there
 * is no second screen, and there is no tap required to record agreement.
 *
 * Drawing it records nothing. `ChatListScreen` records on the first use of the list while this
 * is on it, which is what the policy page calls continued use.
 *
 * A polite live region: it arrives after a sync, not on a screen change, so TalkBack would
 * otherwise never say it appeared.
 */
@Composable
internal fun PolicyNotice(policyUrl: String, onDismiss: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            linkedSentence(
                template = stringResource(Res.string.policy_updated),
                linkText = stringResource(Res.string.privacy_policy),
                url = policyUrl,
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(onDismiss) { Text(stringResource(Res.string.policy_notice_dismiss)) }
    }
}

private fun Modifier.policyUseWatch(version: Int?, onUse: () -> Unit): Modifier = if (version == null) {
    this
} else {
    pointerInput(version) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            onUse()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class) // the common BackHandler, as AuthScreen's
@Composable
fun ChatListScreen(
    vm: ChatListViewModel,
    onOpenConversation: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onNewGroup: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenLocked: () -> Unit = {},
    /**
     * An invite code that arrived as a LINK, or null.
     *
     * It opens the dialog a pasted code opens, with the code already in the field — and stops
     * there. The preview and the Join tap are untouched, which is what keeps a link-borne code
     * on the same two-step path as a pasted one; nothing here joins anything.
     */
    inviteCode: String? = null,
    /**
     * Called once the code above has been put in the field, so returning here later does not
     * re-open a dialog the user already dismissed.
     */
    onInviteHandled: () -> Unit = {},
    onOpenRequests: () -> Unit = {},
    /** Where [PolicyNotice]'s link and `HubRow.PrivacyPolicy` both open. */
    policyUrl: String = "",
) {
    val ui by vm.ui.collectAsState()
    val newChat by vm.newChat.collectAsState()
    var peer by remember { mutableStateOf("") }
    var foldersOpen by remember { mutableStateOf(false) }

    LaunchedEffect(ui.loaded) {
        if (ui.loaded) vm.reportFullyDrawn()
    }

    val threadState by vm.threadState.collectAsState()
    var newChatOpen by remember { mutableStateOf(false) }

    vm.updatePrompt.collectAsState().value?.let { offer -> UpdatePrompt(offer, vm::updatePromptAnswered) }

    /*
     * The join dialog's whole state, as ONE nullable: non-null IS open, and the string is the
     * value the field starts from ("" when the user opened it from the menu).
     *
     * It was an `open` flag beside a `seed` string, and the pair is what made the bug: closing
     * the dialog cleared the flag and left the seed behind, so a link's code — dismissed
     * minutes earlier — was still sitting in the field the next time the menu opened it. One
     * variable cannot be half-cleared.
     */
    var joinSeed by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(inviteCode) {
        inviteCode?.let {
            joinSeed = it
            onInviteHandled()
        }
    }

    val policyVersion by vm.policyNotice.collectAsState()

    val selection by vm.selection.collectAsState()
    BackHandler(enabled = ui.tab == ChatTab.Archived) { vm.selectTab(ChatTab.All) }
    BackHandler(enabled = selection.isNotEmpty()) { vm.clearSelection() }
    val snackbar = remember { SnackbarHostState() }
    val archiveWithUndo = rememberArchiveWithUndo(vm, snackbar)

    Scaffold(
        modifier = Modifier.policyUseWatch(policyVersion, vm::policyUsed),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (ui.tab != ChatTab.Archived) {
                FloatingActionButton(
                    onClick = { newChatOpen = true },
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(Res.string.cd_new_chat))
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ChatListHeader(threadState, onOpenSettings, onOpenSearch, chatSelectionBar(vm, ui, selection, archiveWithUndo))

            if (policyVersion != null) PolicyNotice(policyUrl, onDismiss = vm::policyDismissed)

            // The status strip: my entry first, then peers with live stories, unviewed rings
            // accented. Renders from the in-memory snapshot and disappears entirely when the
            // world is empty of stories AND mine — a strip of nothing is chrome.
            StoryStrip(vm)

            TabStrip(ui, onSelect = vm::selectTab, onManageFolders = { foldersOpen = true })
            if (foldersOpen) FolderSheet(vm, ui.folders, onDismiss = { foldersOpen = false })

            LazyColumn(Modifier.fillMaxSize()) {
                destinationRows(vm, ui, onOpenRequests, onOpenLocked)
                chatRows(vm, ui, selection, onOpenConversation, archiveWithUndo)
                if (ui.loaded && ui.rows.isEmpty()) {
                    item(key = "empty") {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 64.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                when (ui.tab) {
                                    ChatTab.Unread -> stringResource(Res.string.empty_all_caught_up)
                                    ChatTab.Archived -> stringResource(Res.string.empty_nothing_archived)
                                    is ChatTab.InFolder -> stringResource(Res.string.empty_nothing_filed_here)
                                    else -> stringResource(Res.string.empty_no_conversations)
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (ui.tab == ChatTab.All) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    stringResource(Res.string.empty_start_one_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (newChatOpen) {
        NewChatSheet(
            peer = peer,
            state = newChat,
            onPeerChange = {
                peer = it
                if (newChat.error != null) vm.dismissNewChatError()
            },
            onStart = {
                vm.startConversation(peer) { cid ->
                    peer = ""
                    newChatOpen = false
                    onOpenConversation(cid)
                }
            },
            onNewGroup = {
                newChatOpen = false
                onNewGroup()
            },
            onJoinWithLink = {
                newChatOpen = false
                // An EMPTY seed, not the last one: opening this from the menu is a fresh act,
                // and pre-filling it with a code from some earlier link would preview a group
                // the user never asked about.
                joinSeed = ""
            },
            onDismiss = { newChatOpen = false },
        )
    }

    joinSeed?.let { seed ->
        JoinWithLinkDialog(vm, seed, onDismiss = { joinSeed = null }, onJoined = { cid ->
            joinSeed = null
            onOpenConversation(cid)
        })
    }
}

/**
 * Joining by invite link.
 *
 * The code is pasted, PREVIEWED, and only then joined. A one-tap join would mean a link from
 * anywhere puts a person into a room of up to five hundred strangers before they have seen its
 * name, and the preview endpoint exists precisely so that is not the shape. The two refusals
 * are distinguished for the same reason: a preview that came back empty is a dead code and a
 * join that failed afterwards is not, and one message for both would send a user hunting for a
 * new link when their connection was the problem.
 */
@Composable
private fun JoinWithLinkDialog(vm: ChatListViewModel, seed: String = "", onDismiss: () -> Unit, onJoined: (String) -> Unit) {
    // Seeded from a link when one brought the user here and empty otherwise. A seed is a
    // starting value, not a decision: the field is editable, the preview still has to be
    // fetched, and Join is still a second tap.
    var raw by remember(seed) { mutableStateOf(seed) }
    var preview by remember { mutableStateOf<InvitePreview?>(null) }
    var error by remember { mutableStateOf<StringResource?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.join_link_title)) },
        text = {
            Column {
                val found = preview
                if (found == null) {
                    SkeinField(raw, { raw = it }, stringResource(Res.string.label_invite_link), Modifier.fillMaxWidth())
                } else {
                    Text(
                        found.title.orEmpty(),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        stringResource(Res.string.invite_member_count, found.memberCount.toString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        // The code inside a pasted invite link, or the trimmed input when it
                        // is not one — see the docblock above, and the parser's own file.
                        val code = inviteCodeFrom(raw)
                        if (preview == null) {
                            val found = vm.previewInvite(code)
                            if (found == null) error = Res.string.join_link_invalid else preview = found
                        } else {
                            val cid = vm.joinInvite(code)
                            if (cid == null) error = Res.string.join_link_failed else onJoined(cid)
                        }
                        busy = false
                    }
                },
                enabled = !busy && raw.isNotBlank(),
            ) {
                Text(
                    if (preview == null) {
                        stringResource(Res.string.action_join_with_link)
                    } else {
                        stringResource(Res.string.action_join_group)
                    },
                )
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** The chat list's title while the connection is not live. */
@Composable
private fun ConnectionTitleText(text: String, modifier: Modifier) = Text(
    text,
    style = MaterialTheme.typography.titleLarge,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = modifier,
)

private fun chatSelectionBar(
    vm: ChatListViewModel,
    ui: ChatListUi,
    selection: Set<String>,
    archiveWithUndo: (List<String>, Boolean) -> Unit,
): (@Composable () -> Unit)? = if (selection.isEmpty()) {
    null
} else {
    { ChatSelectionBar(vm, ui, ui.rows.filter { it.id in selection }, ui.tab == ChatTab.Archived, locked = false, archiveWithUndo) }
}

/**
 * The Requests, Archived and Locked chats destinations above the chats, on the All tab.
 */
private fun LazyListScope.destinationRows(vm: ChatListViewModel, ui: ChatListUi, onOpenRequests: () -> Unit, onOpenLocked: () -> Unit) {
    if (ui.tab == ChatTab.All && ui.requestCount > 0) {
        item(key = "requests-destination") {
            RequestsChatsRow(ui.requestCount) {
                vm.clearSelection()
                onOpenRequests()
            }
        }
    }
    /*
     * The Archived destination row, on the All tab only, while anything is archived. Its number
     * is the archived list counted. Behind it is one FLAT list across every folder.
     */
    if (ui.tab == ChatTab.All && ui.archived.any) {
        item(key = "archived-destination") {
            ArchivedChatsRow(ui.archived.unreadChats) { vm.selectTab(ChatTab.Archived) }
        }
    }
    /*
     * The Locked chats destination, beside Archived and on the same terms: the All tab only,
     * and only when there is something behind it. Its rows have already been subtracted from
     * `ui.rows` by the view model, at the one place every tab is fed from — so there is no
     * surface that can forget to filter, which a per-screen filter would eventually be.
     *
     * No unread badge, deliberately. The count of locked chats is not sensitive; how many
     * unread messages are waiting in them is exactly the kind of thing somebody holding the
     * phone should not learn without authenticating, and the lock is worth very little if the
     * list still says "3 unread".
     */
    if (ui.tab == ChatTab.All && ui.lockedCount > 0) {
        item(key = "locked-destination") {
            LockedChatsRow(ui.lockedCount) {
                vm.clearSelection()
                onOpenLocked()
            }
        }
    }
}

/** The chats, each with its swipe actions and the selection. */
private fun LazyListScope.chatRows(
    vm: ChatListViewModel,
    ui: ChatListUi,
    selection: Set<String>,
    onOpenConversation: (String) -> Unit,
    archiveWithUndo: (cids: List<String>, archive: Boolean) -> Unit,
) {
    items(ui.rows, key = { it.id }) { row ->
        val archived = ui.tab == ChatTab.Archived
        val markRead = markAction(row.unread, row.marked_unread) == MarkAction.MarkRead
        ChatSwipe(
            enabled = selection.isEmpty(),
            archived = archived,
            markRead = markRead,
            onArchive = { archiveWithUndo(listOf(row.id), !archived) },
            onMark = { if (markRead) vm.markRead(row.id) else vm.markUnread(row.id) },
        ) { actions -> ChatRow(vm, ui, row, onOpenConversation, selection, actions) }
        ListDivider()
    }
}

/**
 * Wordmark, the sync thread, and the persistent search pill. The pill is a read-only surface
 * rather than a live field: the query lives in SearchViewModel, so an editable field here
 * would strand the first characters typed or push the query into a route argument. While chats
 * are selected, [selectionBar] takes the wordmark's row; the thread and the pill stay, so the
 * list does not jump.
 */
@Composable
private fun ChatListHeader(
    threadState: ThreadState,
    onOpenSettings: () -> Unit,
    onOpenSearch: () -> Unit,
    selectionBar: (@Composable () -> Unit)? = null,
) {
    if (selectionBar != null) selectionBar() else ChatListTitle(threadState, onOpenSettings)
    // The signature: connectivity as a thread. Flat when live, weaving while the socket works
    // its way back, frayed when the radio is genuinely gone. This is the app's only top-level
    // progress surface — there is no spinner to race it.
    SyncThread(threadState)
    Spacer(Modifier.height(10.dp))
    Surface(
        onClick = onOpenSearch,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(Res.string.search_messages),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(10.dp))
}

/** The wordmark's row: the name, or the connection in words, and Settings. */
@Composable
private fun ChatListTitle(threadState: ThreadState, onOpenSettings: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (rememberConnectionTitle(threadState)) {
            ConnectionTitle.Waiting -> ConnectionTitleText(stringResource(Res.string.connection_waiting), Modifier.weight(1f))

            ConnectionTitle.Connecting -> ConnectionTitleText(stringResource(Res.string.connection_connecting), Modifier.weight(1f))

            null -> Text(
                stringResource(Res.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
        }
        IconButton(onClick = onOpenSettings) {
            Icon(
                Icons.Filled.Settings,
                contentDescription = stringResource(Res.string.cd_settings),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The poll composer: a question, a growing list of options, and the multi-select choice.
 *
 * The dialog opens with two empty options because two is the minimum a poll can have — the
 * server refuses one — so starting at two puts the user in a legal state rather than one they
 * must repair. A new blank field appears when the last one is filled, up to the server's own
 * ceiling of twelve, so adding a third choice needs no button and reaching twelve needs no
 * explanation.
 */
@Composable
internal fun PollComposer(onDismiss: () -> Unit, onSend: (String, List<String>, Boolean) -> Unit) {
    var question by remember { mutableStateOf("") }
    var options by remember { mutableStateOf(listOf("", "")) }
    var multi by remember { mutableStateOf(false) }

    val filled = options.map { it.trim() }.filter { it.isNotEmpty() }
    val sendable = question.isNotBlank() && filled.size >= 2

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.poll_new)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    label = { Text(stringResource(Res.string.poll_question)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                options.forEachIndexed { index, option ->
                    OutlinedTextField(
                        value = option,
                        onValueChange = { text ->
                            val next = options.toMutableList().also { it[index] = text }
                            // Grow only from the last field, and only up to the server's own
                            // ceiling: a blank appended mid-list would move every field below
                            // it under the user's finger.
                            if (index == next.lastIndex && text.isNotBlank() && next.size < POLL_MAX_OPTIONS) {
                                next.add("")
                            }
                            options = next
                        },
                        label = { Text(stringResource(Res.string.poll_option, index + 1)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = multi, onCheckedChange = { multi = it })
                    Text(stringResource(Res.string.poll_allow_multiple), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSend(question, filled, multi) }, enabled = sendable) {
                Text(stringResource(Res.string.poll_create))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * The contact picker: the profiles this device already holds, nothing else. Deliberately NOT a
 * directory search — a card names someone the sender knows of, and a search box here would be
 * a username oracle the mention resolver refused to be.
 */
@Composable
internal fun ContactPicker(candidates: List<chat.skein.db.User>, onDismiss: () -> Unit, onPick: (chat.skein.db.User) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.contact_picker_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                candidates.take(CONTACT_PICKER_LIMIT).forEach { user ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onPick(user) }
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val shown = user.display_name.ifBlank { user.username }
                        Box(
                            Modifier.size(32.dp).clip(CircleShape).background(SkeinPalette.spoolFor(shown)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                shown.take(1).uppercase(),
                                color = androidx.compose.ui.graphics.Color.White,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        Column {
                            Text(shown, style = MaterialTheme.typography.bodyMedium)
                            Text("@${user.username}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * A dialog is a list, not a directory: enough to cover a 5000-user deployment's real
 * acquaintance graph, few enough to stay scrollable.
 */
private const val CONTACT_PICKER_LIMIT = 50

/**
 * The server's `polls_options_bounded` ceiling, mirrored so the composer stops where it will.
 */
private const val POLL_MAX_OPTIONS = 12

/** Enough chips to disambiguate, few enough to stay one row on a phone. */
internal const val MENTION_CHIP_LIMIT = 4

/** One attach-row action: a quiet chip, madder-tinted while a mode is selected. */
@Composable
internal fun AttachChip(label: String, enabled: Boolean, selected: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.extraLarge,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

/** The inset hairline between rows — from the text edge, not the screen edge. */
@Composable
internal fun ListDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 74.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outline,
    )
}

/**
 * Unread count as a badge. Madder for a conversation that will alert; the outline shade when
 * it is muted or aggregated — the color IS the mute indicator, so no extra glyph.
 */
@Composable
private fun UnreadBadge(count: Long, muted: Boolean) {
    val bg = if (muted) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.secondary
    val fg = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSecondary
    Box(
        Modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (count > 99) stringResource(Res.string.unread_badge_overflow) else "$count",
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
        )
    }
}

/**
 * A chat marked as unread with nothing unread: a 10 dp circle, madder or the muted grey
 * ([unreadDotColor]), named for TalkBack.
 */
@Composable
private fun UnreadDot(muted: Boolean) {
    val label = stringResource(Res.string.cd_marked_unread)
    Box(
        Modifier.size(10.dp)
            .clip(CircleShape)
            .background(unreadDotColor(MaterialTheme.colorScheme, muted))
            .semantics { contentDescription = label },
    )
}

/**
 * `HH:mm` today, `Yesterday`, else `dd/MM` — the row stamp every messenger reader expects.
 *
 * Pure and non-composable, unchanged: [chat.skein.ui.presenceText] composes its "last seen …"
 * line from this — a pure, Compose-free function whose own tests assert exact English output
 * (see `EventText.kt`'s standing rule) — so its return type stays `String`. [listStampText]
 * below is the localised sibling for the two call sites that render this to the user.
 */
internal fun listStamp(millis: Long?, now: Long): String {
    if (millis == null || millis <= 0) return ""
    val zone = TimeZone.currentSystemDefault()
    val at = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    return when (at.date) {
        today -> "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"
        today.minus(1, DateTimeUnit.DAY) -> "Yesterday"
        else -> "${at.day.toString().padStart(2, '0')}/${at.month.number.toString().padStart(2, '0')}"
    }
}

/**
 * [listStamp], localised at the composable call site — same rationale as [dayLabelText]: the
 * clock digits need no translation, only the "Yesterday" case does, and the branch is
 * deliberately duplicated rather than threading a resource lookup through the pure,
 * `presenceText`-shared original.
 */
@Composable
internal fun listStampText(millis: Long?, now: Long): String {
    if (millis == null || millis <= 0) return ""
    val zone = TimeZone.currentSystemDefault()
    val at = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    return when (at.date) {
        today -> "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"
        today.minus(1, DateTimeUnit.DAY) -> stringResource(Res.string.yesterday)
        else -> "${at.day.toString().padStart(2, '0')}/${at.month.number.toString().padStart(2, '0')}"
    }
}

/**
 * `HH:mm`, the in-bubble stamp — the day context is the separator's job, not this one's.
 */
internal fun bubbleStamp(millis: Long): String {
    if (millis <= 0) return ""
    val at = Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.currentSystemDefault())
    return "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"
}

/**
 * What the day chip says: "Today", "Yesterday", the weekday within the last six days, the day
 * and month earlier this year, and the day, month and year before that. Pure, so
 * `DayLabelTest` covers each branch; [dayLabelText] words it from string resources, because
 * commonMain's `kotlinx-datetime` has no localised names. Day breaks themselves are compared
 * as local dates by [transcriptRows], so the old string comparator `dayLabel` is gone.
 */
internal sealed interface DayLabel {
    data object Today : DayLabel

    data object Yesterday : DayLabel

    data class Weekday(val day: DayOfWeek) : DayLabel

    data class DayMonth(val day: Int, val month: Month) : DayLabel

    data class DayMonthYear(val day: Int, val month: Month, val year: Int) : DayLabel
}

internal fun dayLabelOf(millis: Long, now: Long, zone: TimeZone): DayLabel {
    val d = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone).date
    val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(zone).date
    return when {
        d == today -> DayLabel.Today
        d == today.minus(1, DateTimeUnit.DAY) -> DayLabel.Yesterday
        d < today && d >= today.minus(WEEKDAY_SPAN, DateTimeUnit.DAY) -> DayLabel.Weekday(d.dayOfWeek)
        d.year == today.year -> DayLabel.DayMonth(d.day, d.month)
        else -> DayLabel.DayMonthYear(d.day, d.month, d.year)
    }
}

/** A weekday names a date within the last six days. */
private const val WEEKDAY_SPAN = 6

@Composable
internal fun dayLabelText(millis: Long, now: Long, zone: TimeZone): String = when (val label = dayLabelOf(millis, now, zone)) {
    DayLabel.Today -> stringResource(Res.string.today)

    DayLabel.Yesterday -> stringResource(Res.string.yesterday)

    is DayLabel.Weekday -> stringResource(weekdayName(label.day))

    is DayLabel.DayMonth -> stringResource(Res.string.date_day_month, label.day, stringResource(monthName(label.month)))

    is DayLabel.DayMonthYear -> stringResource(
        Res.string.date_day_month_year,
        label.day,
        stringResource(monthName(label.month)),
        label.year,
    )
}

internal fun weekdayName(day: DayOfWeek): StringResource = when (day) {
    DayOfWeek.MONDAY -> Res.string.weekday_monday
    DayOfWeek.TUESDAY -> Res.string.weekday_tuesday
    DayOfWeek.WEDNESDAY -> Res.string.weekday_wednesday
    DayOfWeek.THURSDAY -> Res.string.weekday_thursday
    DayOfWeek.FRIDAY -> Res.string.weekday_friday
    DayOfWeek.SATURDAY -> Res.string.weekday_saturday
    DayOfWeek.SUNDAY -> Res.string.weekday_sunday
}

internal fun monthName(month: Month): StringResource = when (month) {
    Month.JANUARY -> Res.string.month_january
    Month.FEBRUARY -> Res.string.month_february
    Month.MARCH -> Res.string.month_march
    Month.APRIL -> Res.string.month_april
    Month.MAY -> Res.string.month_may
    Month.JUNE -> Res.string.month_june
    Month.JULY -> Res.string.month_july
    Month.AUGUST -> Res.string.month_august
    Month.SEPTEMBER -> Res.string.month_september
    Month.OCTOBER -> Res.string.month_october
    Month.NOVEMBER -> Res.string.month_november
    Month.DECEMBER -> Res.string.month_december
}

/** [dayLabelOf] in the device's own zone, which is where the chip is drawn. */
@Composable
internal fun dayLabelText(millis: Long, now: Long): String = dayLabelText(millis, now, TimeZone.currentSystemDefault())

/**
 * The chip between one day's messages and the next — same register as the web client's.
 */
@Composable
internal fun DaySeparator(label: String) {
    Box(
        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp).testTag(TranscriptTags.DAY_BREAK),
        contentAlignment = Alignment.Center,
    ) {
        DayChip(label)
    }
}

/** The chip alone: the inline day break's, and the floating date's. */
@Composable
internal fun DayChip(label: String, modifier: Modifier = Modifier) {
    val colors = LocalBubbleColors.current
    Text(
        label,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
        color = colors.onChip,
        modifier = modifier
            .shadow(1.dp, RoundedCornerShape(12.dp))
            .background(colors.chipFill, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** The FAB's destination: start a DM by username, or head to group creation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewChatSheet(
    peer: String,
    state: NewChatUi,
    onPeerChange: (String) -> Unit,
    onStart: () -> Unit,
    onNewGroup: () -> Unit,
    onJoinWithLink: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(stringResource(Res.string.new_chat), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = peer,
                onValueChange = onPeerChange,
                label = { Text(stringResource(Res.string.label_username_handle)) },
                singleLine = true,
                isError = state.error != null,
                modifier = Modifier.fillMaxWidth(),
            )
            /*
             * The refusal, which this sheet used not to have at all: a handle it could not
             * resolve returned null into a `?.let` and nothing happened, so a mistyped name
             * and a tap that did not register looked identical. Missing and unreachable are
             * separate sentences on purpose -- telling someone whose network blinked that no
             * such person exists sends them to re-check a spelling that was right.
             */
            state.error?.let { message ->
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onStart,
                enabled = peer.isNotBlank() && !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(Res.string.action_start_chat)) }
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = onJoinWithLink, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.action_join_with_link))
            }
            TextButton(onClick = onNewGroup, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.action_new_group))
            }
        }
    }
}

/**
 * The tab strip: All · Unread · one tab per folder in `(position, id)` order.
 *
 * Every tab is `chatList` with different arguments and nothing else — the `ORDER BY` is the
 * same in all of them, so a tab is a filter over the one list and never a second ordering
 * authority.
 */
@Composable
private fun TabStrip(ui: ChatListUi, onSelect: (ChatTab) -> Unit, onManageFolders: () -> Unit) {
    if (ui.tab == ChatTab.Archived) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { onSelect(ChatTab.All) }) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(Res.string.cd_back_to_chats),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(stringResource(Res.string.archived), style = MaterialTheme.typography.titleLarge)
        }
        return
    }
    LazyRow(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item(key = "tab-all") { TabChip(stringResource(Res.string.tab_all), ui.tab == ChatTab.All) { onSelect(ChatTab.All) } }
        item(key = "tab-unread") {
            TabChip(stringResource(Res.string.tab_unread), ui.tab == ChatTab.Unread, count = ui.unreadChats) { onSelect(ChatTab.Unread) }
        }
        items(ui.folders, key = { "tab-${it.id}" }) { folder ->
            TabChip(folder.name, ui.tab == ChatTab.InFolder(folder.id)) { onSelect(ChatTab.InFolder(folder.id)) }
        }
        item(key = "tab-manage") {
            Surface(
                onClick = onManageFolders,
                shape = MaterialTheme.shapes.extraLarge,
                color = Color.Transparent,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = stringResource(Res.string.cd_manage_folders),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
}

/** A pill chip: filled indigo when selected, quiet outline otherwise. */
@Composable
private fun TabChip(label: String, selected: Boolean, count: Long = 0, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraLarge,
        color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
        border = if (selected) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            Modifier.padding(start = 14.dp, end = if (count > 0) 8.dp else 14.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                // The display bound belongs here and not in the name validator: even a
                // twelve-character folder name overflows a tab on a narrow phone, which is why
                // `DisplayNames`' 50-code-point storage bound was reused rather than
                // tightened.
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 140.dp),
            )
            if (count > 0) {
                Spacer(Modifier.width(6.dp))
                UnreadBadge(count = count, muted = false)
            }
        }
    }
}

/**
 * One conversation.
 *
 * @param selection the chat list's selection, or null where rows cannot be selected (message
 *   requests, which are held apart from filing).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(
    vm: ChatListViewModel,
    ui: ChatListUi,
    row: ChatList,
    onOpenConversation: (String) -> Unit,
    selection: Set<String>? = null,
    /** [ChatSwipe]'s custom actions, on this node because it is the one TalkBack focuses. */
    actions: Modifier = Modifier,
) {
    val muted = ui.muted(row)
    val selected = selection != null && row.id in selection
    val selecting = !selection.isNullOrEmpty()

    Box(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .then(rememberSelectionWash(selected))
            .combinedClickable(
                onClick = { if (selecting) vm.toggleSelect(row.id) else onOpenConversation(row.id) },
                onLongClick = if (selection == null) null else ({ vm.toggleSelect(row.id) }),
            )
            .then(actions)
            .then(if (selection == null) Modifier else Modifier.semantics { this.selected = selected }),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // [chatTitle]: the SQL-resolved title, Saved Messages by name, the id only for a
            // one-round-trip stub. `display_deleted` wins over all of them: a DM whose peer
            // has been deleted names nobody.
            val deleted = row.display_deleted == 1L
            val name = chatTitle(row)
            Box {
                Avatar(deleted, name, row.display_avatar_url)
                if (selected) SelectedCheck(Modifier.align(Alignment.BottomEnd))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // Pinned still sorts first INSIDE Archived — one ordering rule applied to
                    // whichever list is on screen — but archived outranks pinned for
                    // membership: the later intent is the current one.
                    if (row.pinned > 0) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "◆",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        listStampText(row.last_message_at, remember { Clock.System.now().toEpochMilliseconds() }),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (row.unread > 0 && !muted) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        // NOT the raw preview: `last_message_preview` is a marker namespace
                        // (deleted / voice / one per system-message kind), and rendering it
                        // verbatim put a control character on screen.
                        remember(row.draft) { row.draft?.let { isolateLinks(Markdown.plain(it)) } }
                            ?.let { stringResource(Res.string.draft_prefix, it) }
                            ?: ui.preview(row).orEmpty(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (row.draft != null) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f),
                    )
                    // A muted conversation still shows its own unread count and still appears
                    // under an unread filter — mute affects alerting only. Here the mute IS
                    // the badge's color: madder alerts, the outline shade does not. A chat
                    // marked as unread with nothing unread shows the dot.
                    when (val indicator = rowIndicator(row.unread, row.marked_unread)) {
                        is RowIndicator.Count -> {
                            Spacer(Modifier.width(8.dp))
                            UnreadBadge(count = indicator.n, muted = muted)
                        }

                        RowIndicator.Dot -> {
                            Spacer(Modifier.width(8.dp))
                            UnreadDot(muted = muted)
                        }

                        RowIndicator.None -> Unit
                    }
                }
            }
        }
    }
}

/**
 * Folder management: create, rename, reorder, delete.
 *
 * Create is disabled while the device is offline and says why, rather than accepting the
 * gesture and failing it later.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderSheet(vm: ChatListViewModel, folders: List<Folder>, onDismiss: () -> Unit) {
    val sheet by vm.folderSheet.collectAsState()
    var name by remember { mutableStateOf("") }
    var order by remember(folders) { mutableStateOf(folders) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf<String?>(null) }
    var filedHere by remember { mutableStateOf(0L) }

    LaunchedEffect(confirming) {
        confirming?.let { filedHere = vm.conversationsIn(it) }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.folders), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onDismiss) { Text(stringResource(Res.string.done)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                SkeinField(name, { name = it }, stringResource(Res.string.placeholder_new_folder), Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    {
                        vm.createFolder(name)
                        name = ""
                    },
                    enabled = sheet.online && !sheet.busy && name.isNotBlank(),
                ) { Text(stringResource(Res.string.create)) }
            }
            // The sentence the disabled button owes the user: an affordance that is greyed out
            // and silent is one they will keep tapping.
            if (!sheet.online) {
                Text(
                    stringResource(Res.string.folders_offline_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            sheet.error?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(vm::dismissFolderError) { Text(stringResource(Res.string.ok)) }
                }
            }
            order.forEachIndexed { index, folder ->
                FolderRow(
                    folder = folder,
                    renaming = renaming == folder.id,
                    canAct = sheet.online && !sheet.busy,
                    atTop = index == 0,
                    atBottom = index == order.size - 1,
                    onMove = { delta -> order = order.swapped(index, index + delta) },
                    onRename = { text ->
                        vm.renameFolder(folder.id, text)
                        renaming = null
                    },
                    onStartRename = { renaming = folder.id },
                    onCancelRename = { renaming = null },
                    onDelete = { confirming = folder.id },
                )
            }
            if (order.map { it.id } != folders.map { it.id }) {
                FilledTonalButton(
                    { vm.reorderFolders(order.map { it.id }) },
                    enabled = sheet.online && !sheet.busy,
                    modifier = Modifier.padding(top = 4.dp),
                ) { Text(stringResource(Res.string.action_apply_order)) }
            }
            confirming?.let { id ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (filedHere == 1L) {
                            stringResource(Res.string.folder_delete_confirm_one, filedHere)
                        } else {
                            stringResource(Res.string.folder_delete_confirm_many, filedHere)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton({ confirming = null }) { Text(stringResource(Res.string.cancel)) }
                    TextButton(
                        {
                            vm.deleteFolder(id)
                            confirming = null
                        },
                        enabled = sheet.online && !sheet.busy,
                    ) { Text(stringResource(Res.string.delete), color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

/** One folder's line in the sheet: name, reorder arrows, rename and delete as icons. */
@Composable
private fun FolderRow(
    folder: Folder,
    renaming: Boolean,
    canAct: Boolean,
    atTop: Boolean,
    atBottom: Boolean,
    onMove: (Int) -> Unit,
    onRename: (String) -> Unit,
    onStartRename: () -> Unit,
    onCancelRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (renaming) {
            var text by remember(folder.id) { mutableStateOf(folder.name) }
            SkeinField(text, { text = it }, stringResource(Res.string.rename), Modifier.weight(1f))
            IconButton({ onRename(text) }, enabled = canAct && text.isNotBlank()) {
                Icon(Icons.Filled.Check, contentDescription = stringResource(Res.string.cd_save_name))
            }
            IconButton(onCancelRename) { Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.cd_cancel_rename)) }
        } else {
            Text(
                folder.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton({ onMove(-1) }, enabled = !atTop) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(Res.string.cd_move_up))
            }
            IconButton({ onMove(1) }, enabled = !atBottom) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(Res.string.cd_move_down))
            }
            IconButton(onStartRename, enabled = canAct) {
                Icon(Icons.Filled.Edit, contentDescription = stringResource(Res.string.rename), modifier = Modifier.size(18.dp))
            }
            IconButton(onDelete, enabled = canAct) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(Res.string.delete),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * The staged reorder's one operation. Out-of-range is a no-op rather than a throw: the buttons
 * are already disabled at the ends and a crash is not the fallback for a race.
 */
private fun List<Folder>.swapped(from: Int, to: Int): List<Folder> {
    if (to !in indices || from !in indices) return this
    return toMutableList().also { it[from] = it[to].also { _ -> it[to] = this[from] } }
}

/**
 * "Update available": Update starts it through this install's channel, and Not now closes it.
 * Both — and back, and an outside tap, which count as Not now — record the build, so it is
 * offered once per version.
 */
@Composable
private fun UpdatePrompt(offer: UpdateState.Available, onAnswer: (UpdateState.Available, Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(offer, false) },
        title = { Text(stringResource(Res.string.update_prompt_title)) },
        text = { Text(stringResource(Res.string.update_prompt_body)) },
        confirmButton = { TextButton({ onAnswer(offer, true) }) { Text(stringResource(Res.string.update_action)) } },
        dismissButton = { TextButton({ onAnswer(offer, false) }) { Text(stringResource(Res.string.update_not_now)) } },
    )
}

@Composable
internal fun MuteDialog(onDismiss: () -> Unit, onMute: (MuteChoice) -> Unit) {
    var choice by remember { mutableStateOf(MuteChoice.EightHours) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.mute_dialog_title)) },
        text = {
            Column(Modifier.selectableGroup()) {
                MuteChoice.entries.forEach { option ->
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected = choice == option, onClick = { choice = option }, role = Role.RadioButton)
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = choice == option, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            stringResource(
                                when (option) {
                                    MuteChoice.EightHours -> Res.string.mute_8_hours
                                    MuteChoice.OneWeek -> Res.string.mute_1_week
                                    MuteChoice.Always -> Res.string.mute_always
                                },
                            ),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton({ onMute(choice) }) { Text(stringResource(Res.string.ok)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * The results screen: Conversations, then Messages, in one scroll.
 *
 * No result count. It is a second query — `COUNT(*)` over the whole match set — costing more
 * than the page it decorates, and the endpoint deliberately computes none.
 *
 * No "searching…" spinner. The local half answers in milliseconds and the server half arrives
 * when it arrives; a spinner over a list that is already populated is a lie about which half is
 * authoritative.
 */
@Composable
fun SearchScreen(vm: SearchViewModel, onBack: () -> Unit, onOpenConversation: (String) -> Unit, onJump: (SearchResultRow) -> Unit) {
    val ui by vm.ui.collectAsState()
    var query by remember { mutableStateOf("") }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(Res.string.cd_back),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.weight(1f),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(14.dp))
                        Icon(
                            Icons.Filled.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        BasicTextField(
                            value = query,
                            onValueChange = {
                                query = it
                                vm.onQueryChange(it)
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp),
                            decorationBox = { inner ->
                                Box {
                                    if (query.isEmpty()) {
                                        Text(
                                            stringResource(Res.string.search_hint),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                        if (query.isNotEmpty()) {
                            Surface(
                                onClick = vm::submit,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(end = 6.dp),
                            ) {
                                Icon(
                                    Icons.Filled.Search,
                                    contentDescription = stringResource(Res.string.cd_search),
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(6.dp).size(16.dp),
                                )
                            }
                        }
                    }
                }
            }

            // An ambiguous `from:`/`in:` is the ONE thing that interrupts, and only because
            // the client must not guess which Alice was meant.
            ui.pickers.forEach { picker -> SearchPickerRow(picker, vm) }

            LazyColumn(Modifier.fillMaxSize()) {
                // Conversation titles: a filter over the rows the chat list already holds,
                // issuing no request of its own, and presented as its OWN section rather than
                // mixed into the recency ordering — it is not search, it is "find the chat
                // with Priya", which is the second thing a user types into a search box.
                if (ui.titles.isNotEmpty()) {
                    item { SearchSectionHeader(stringResource(Res.string.section_conversations)) }
                    items(ui.titles, key = { "c:${it.id}" }) { row ->
                        val deleted = row.display_deleted == 1L
                        val name = chatTitle(row)
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { onOpenConversation(row.id) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(deleted, name, row.display_avatar_url)
                            Spacer(Modifier.width(14.dp))
                            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (ui.messages.isNotEmpty()) {
                    item { SearchSectionHeader(stringResource(Res.string.section_messages)) }
                    // Keyed on `serverId ?: localId`, the merge's own dedupe key, so a row
                    // that arrived from the local half and is later confirmed by the server
                    // keeps its node instead of being remounted under the user's finger.
                    items(ui.messages, key = { it.key }) { row -> SearchResultCard(row, onJump) }
                }
                /*
                 * Infinite scroll, in `loadOlder`'s shape: a trailing item is composed when it
                 * scrolls into view, and that composition is the request.
                 *
                 * The size guard is load-bearing. A list short enough to fit on screen
                 * composes this item immediately, so without it every keystroke that changed
                 * the result count would fire a server call and defeat the 300 ms policy the
                 * repository owns. A list shorter than one page also has no next page to
                 * fetch.
                 */
                item {
                    if (ui.messages.size >= SearchRepository.PAGE) {
                        LaunchedEffect(ui.messages.size) { vm.loadMore() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchSectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
    )
}

/**
 * One message result: the conversation as context, who said it, when, and the snippet with the
 * matched terms emphasised.
 *
 * A server-only hit is rendered, tapped and jumped to like any other, with one muted line
 * saying the device has not got there yet. Hiding results the device cannot immediately render
 * would make the server half of a *hybrid* search invisible exactly when it is doing its job.
 */
@Composable
private fun SearchResultCard(row: SearchResultRow, onJump: (SearchResultRow) -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable { onJump(row) }.padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (row.conversationSaved) stringResource(Res.string.saved_messages) else row.conversationTitle,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                row.timeText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (row.senderDeleted || row.senderName != null) {
            val name = tombstoneName(row.senderDeleted, row.senderName.orEmpty())
            Text(name, style = MaterialTheme.typography.labelMedium, color = SkeinPalette.spoolFor(name))
        }
        Spacer(Modifier.height(2.dp))
        Text(
            emphasised(row.snippet, row.highlights),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
        )
        if (!row.heldHere) {
            Text(
                NOT_ON_THIS_DEVICE,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outline,
    )
}

/**
 * The starred messages list — the results screen with the field taken off the top.
 *
 * It renders [SearchResultCard], the same composable the search results use, and taps it into
 * the same jump: one card, one jump, and a change to how a message result looks lands on both
 * screens at once.
 */
@Composable
fun StarredScreen(vm: StarredViewModel, onBack: () -> Unit, onJump: (SearchResultRow) -> Unit) {
    val ui by vm.ui.collectAsState()
    LaunchedEffect(Unit) { vm.refresh() }

    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.starred), onBack)
            // The empty state waits for the server. A device whose mirror is empty must not be
            // told it has starred nothing in the frame before the request it has already
            // issued comes back — and a list with rows in it paints immediately either way, so
            // this gates one sentence and never the content.
            if (ui.rows.isEmpty() && ui.settled) {
                Text(
                    stringResource(Res.string.starred_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                // `row.key` is `serverId ?: localId`, the merge's own dedupe key, so an entry
                // that arrived from the local half and is also in the server's page keeps its
                // node instead of being remounted under the user's finger.
                items(ui.rows, key = { it.key }) { row -> SearchResultCard(row, onJump) }
            }
        }
    }
}

/** The snippet's matched spans, emphasised. */
private fun emphasised(text: String, spans: List<IntRange>): AnnotatedString = buildAnnotatedString {
    append(text)
    spans.forEach { addStyle(SpanStyle(fontWeight = FontWeight.Bold), it.first, it.last + 1) }
}

/**
 * An ambiguous `from:`/`in:`, settled by the user.
 *
 * Dismissing is not a refusal — the operator degrades to a bare term and the query still runs,
 * because no query is ever refused for its grammar. The candidate list is capped because a
 * one-letter value can match a great many held records, and the recovery for a name outside
 * the cap is to type one more character, which is the same recovery as for any other query.
 */
@Composable
private fun SearchPickerRow(picker: SearchPicker, vm: SearchViewModel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Text(stringResource(Res.string.search_picker_question, picker.keyword, picker.value), style = MaterialTheme.typography.labelLarge)
        Row(verticalAlignment = Alignment.CenterVertically) {
            picker.candidates.take(MAX_PICKER_CANDIDATES).forEach { candidate ->
                TextButton({ vm.choose(picker, candidate.id) }) {
                    Text(candidate.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton({ vm.dismiss(picker) }) { Text(stringResource(Res.string.action_ignore)) }
        }
    }
}

private const val MAX_PICKER_CANDIDATES = 4

/**
 * The one [ImageLoader] in the product.
 *
 * Why a dependency was admitted at all.
 */
internal fun skeinImageLoader(context: PlatformContext, http: HttpClient): ImageLoader = ImageLoader.Builder(context)
    .components { add(KtorNetworkFetcherFactory(httpClient = { http })) }
    .build()

/**
 * Everything [Avatar] decides, as one value: the monogram it always draws, and the image — if
 * any — it draws over it.
 */
internal data class AvatarRender(val initials: String, val spool: Color, val imageUrl: String?)

internal fun avatarRender(name: String?, avatarUrl: String?): AvatarRender {
    val trimmed = name?.trim().orEmpty()
    val initials = trimmed.split(' ').filter { it.isNotBlank() && !it.first().isSurrogate() }.take(2)
        .map { it.first().uppercaseChar() }.joinToString("")
        .ifEmpty { if (avatarUrl != null) "#" else "?" }
    // Spool color hashed from the name: the same person is the same yarn everywhere.
    return AvatarRender(initials, SkeinPalette.spoolFor(trimmed.ifEmpty { avatarUrl }), avatarUrl)
}

@Composable
internal fun Avatar(name: String?, avatarUrl: String?, onClick: (() -> Unit)? = null, size: Dp = AVATAR_SIZE) {
    val render = avatarRender(name, avatarUrl)
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(render.spool, CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            render.initials,
            style = if (size < AVATAR_SIZE) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge,
            color = Color.White,
        )
        render.imageUrl?.let { url ->
            AsyncImage(
                model = url,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                // The server centre-crops to a square, so this only has to be honest about a
                // reference stored before it did — never a stretched face.
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/**
 * [Avatar], made tombstone-aware: a deleted account draws the bare "?" monogram and no image,
 * whatever this device has cached for the row. The raw fields are passed through unmodified
 * everywhere they are stored — [avatarRender] decides only what is DRAWN — so every call site
 * keeps its own name and avatar-url source and adds one boolean.
 */
@Composable
internal fun Avatar(deleted: Boolean, name: String?, avatarUrl: String?, onClick: (() -> Unit)? = null, size: Dp = AVATAR_SIZE) {
    if (deleted) Avatar(null, null, onClick, size) else Avatar(name, avatarUrl, onClick, size)
}

@Composable
internal fun tombstoneName(deleted: Boolean, name: String): String = if (deleted) stringResource(Res.string.deleted_account) else name

/**
 * A chat list row's name, for every surface that draws one (the chat list, search's
 * conversation section, the forward picker). `display_title` is the group's title or the dm
 * peer's name; Saved Messages ([isSavedMessages]) has neither and is named as the web client
 * names it. The id is the last resort for a `msg.new` stub, which lives for one round trip.
 */
@Composable
internal fun chatTitle(row: ChatList): String = when {
    row.display_deleted == 1L -> stringResource(Res.string.deleted_account)
    isSavedMessages(row.type, row.member_count) -> stringResource(Res.string.saved_messages)
    else -> row.display_title ?: row.id
}

internal val AVATAR_SIZE = 44.dp

@Composable
private fun AvatarControl(name: String?, avatarUrl: String?, enabled: Boolean, onPick: () -> Unit, onClear: (() -> Unit)? = null) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Avatar(
            name,
            avatarUrl,
            onClick = {
                when {
                    !enabled -> Unit
                    avatarUrl != null && onClear != null -> menu = true
                    else -> onPick()
                }
            },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.action_change_photo)) },
                onClick = {
                    menu = false
                    onPick()
                },
            )
            if (onClear != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.action_remove_photo)) },
                    onClick = {
                        menu = false
                        onClear()
                    },
                )
            }
        }
    }
}

/** One top bar for the utility screens: back arrow, title, optional trailing slot. */
@Composable
internal fun ScreenHeader(title: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.cd_back))
        }
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing()
    }
}

/**
 * The form field, in the app's shape language: soft-cornered, filled, no floating frame.
 */
@Composable
internal fun SkeinField(value: String, onValue: (String) -> Unit, label: String, modifier: Modifier = Modifier, isError: Boolean = false) {
    OutlinedTextField(
        value,
        onValue,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier,
    )
}

/** A small status pill — "Admin", "This device" — quiet by construction. */
@Composable
private fun TagChip(text: String, emphasis: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (emphasis) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (emphasis) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/**
 * The minimal viewer: the decoded original, a dismiss, a share.
 *
 * It opens on whatever is already on disk — the thumbnail, typically — and swaps to the
 * original when the download lands, which is a re-render of the row rather than a state machine
 * here, because the ViewModel reads the `attachment` row as a Flow.
 */
@Composable
fun MediaViewerScreen(vm: MediaViewerViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val reduceMotion = rememberReduceMotion()
    val playing = ui.animated && ui.original && !reduceMotion
    val image = if (playing) null else rememberDecodedImage(ui.path, VIEWER_MAX_EDGE, vm::decode)

    Scaffold(containerColor = Color.Black) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onBack) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(Res.string.cd_close_viewer), tint = Color.White)
                }
                Spacer(Modifier.weight(1f))
                // Sharing the thumbnail would be sharing a 512-px copy of the user's photo
                // without saying so; the action waits for the original.
                TextButton(vm::share, enabled = ui.original) {
                    Text(stringResource(Res.string.action_share), color = if (ui.original) Color.White else Color.White.copy(alpha = 0.4f))
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (playing) {
                    AsyncImage(
                        model = requireNotNull(ui.path).toPath(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (image != null) {
                    Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                } else {
                    CircularProgressIndicator(color = Color.White)
                }
            }
        }
    }
}

private const val VIEWER_MAX_EDGE = 2048

@Composable
fun GalleryScreen(vm: GalleryViewModel, onBack: () -> Unit, onViewImage: (String) -> Unit = {}) {
    val filter by vm.filter.collectAsState()
    val entries by vm.entries.collectAsState()

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.section_media_files), onBack)

            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // The composer's own chip, reused rather than a second selectable pill: it
                // already carries the selected/unselected colour pair this needs.
                GalleryFilter.entries.forEach { option ->
                    val label = stringResource(
                        when (option) {
                            GalleryFilter.Visual -> Res.string.gallery_media
                            GalleryFilter.Documents -> Res.string.gallery_docs
                            GalleryFilter.Voice -> Res.string.gallery_voice
                        },
                    )
                    AttachChip(label, enabled = true, selected = option == filter) { vm.setFilter(option) }
                }
            }

            if (entries.isEmpty()) {
                // One sentence, and deliberately not an illustration or a call to action: an
                // empty grouping is the ordinary state of a conversation nobody has sent a
                // voice note in, and it is not a problem to be solved.
                Text(
                    stringResource(Res.string.gallery_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
                return@Column
            }

            val grid = rememberLazyGridState()
            LazyVerticalGrid(
                columns = GridCells.Fixed(GALLERY_COLUMNS),
                state = grid,
                contentPadding = PaddingValues(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(entries, key = { it.localId }) { entry ->
                    GalleryCell(
                        entry = entry,
                        onTap = { vm.open(entry, onViewImage) },
                        onNeedThumbnail = { vm.ensureThumbnail(entry.localId) },
                        decode = vm::decodeImage,
                    )
                }
                // Reaching the end IS the request for the next page — there is no button,
                // because "load more" is not a decision a user should have to make about a
                // grid they are already scrolling. Keyed on the size so a window that returned
                // nothing new does not ask again in a loop.
                item {
                    LaunchedEffect(entries.size) { vm.loadMore() }
                }
            }
        }
    }
}

/**
 * One cell: a square, the thumbnail if this kind has one, and the honest label if it does not.
 *
 * Square rather than the row's aspect box, which is the one place the grid deliberately
 * differs from the bubble: a grid of mixed aspect ratios is a ragged grid, and the picture is
 * cropped for the *index* while the bubble and the viewer still show it whole.
 */
@Composable
private fun GalleryCell(
    entry: GalleryEntry,
    onTap: () -> Unit,
    onNeedThumbnail: () -> Unit,
    decode: suspend (String, Int) -> ImageBitmap?,
) {
    val attachment = entry.attachment
    val evicted = attachment.state == AttachmentState.EVICTED
    val visual = attachment.kind == AttachmentKind.IMAGE || attachment.kind == AttachmentKind.VIDEO

    // The thumbnail is ≤64 KB and is never evicted server-side, so this is safe on an evicted
    // row — and is exactly what makes "the picture survives the budget" true here too.
    if (visual) {
        LaunchedEffect(attachment.thumbPath, attachment.serverId) {
            if (attachment.thumbPath == null && attachment.serverId != null) onNeedThumbnail()
        }
    }
    val blur = remember(attachment.blurhash) {
        attachment.blurhash?.let { BlurHash.decode(it, BLURHASH_EDGE, BLURHASH_EDGE) }?.toImageBitmap()
    }
    val thumbnail = if (visual) {
        rememberDecodedImage(attachment.thumbPath ?: attachment.localPath, GALLERY_CELL_MAX_EDGE, decode)
    } else {
        null
    }

    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onTap),
        contentAlignment = Alignment.Center,
    ) {
        blur?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        thumbnail?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }

        when {
            attachment.kind == AttachmentKind.DOCUMENT -> Column(
                Modifier.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(fileGlyph(attachment.mime), style = MaterialTheme.typography.titleMedium)
                Text(
                    documentLabel(attachment),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }

            attachment.kind == AttachmentKind.VOICE -> Column(
                Modifier.padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("▶", style = MaterialTheme.typography.titleMedium)
                Text(formatDuration(attachment.durationMs), style = MaterialTheme.typography.labelSmall)
            }

            attachment.kind == AttachmentKind.VIDEO && !evicted ->
                Text("▶", style = MaterialTheme.typography.headlineSmall)

            else -> Unit
        }

        if (evicted) {
            Text(
                NOT_AVAILABLE,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(4.dp),
            )
        }

        // The grid shows thumbnails only — no playback, and no automatic fetch of the
        // original, which is exactly why this needs nothing beyond the row's own `animated`
        // flag: a mark, not a decision.
        if (attachment.animated) {
            Text(
                "GIF",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
            )
        }
    }
}

private const val GALLERY_COLUMNS = 3

private const val GALLERY_CELL_MAX_EDGE = 256

/** Title, optional avatar, and a member picker driven by the exact username lookup. */
@Composable
fun CreateGroupScreen(vm: CreateGroupViewModel, onBack: () -> Unit, onCreated: (String) -> Unit) {
    val ui by vm.ui.collectAsState()

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.new_group), onBack)

            SkeinField(
                ui.title,
                vm::setTitle,
                stringResource(Res.string.placeholder_group_name),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                isError = ui.title.isNotEmpty() && ui.titleError != null,
            )
            if (ui.title.isNotEmpty()) {
                ui.titleError?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            // No "image URL" field: the server accepts only its own avatar references now, so
            // a group photo is set by upload from the member list once the group exists.

            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                SkeinField(ui.lookup, vm::setLookup, stringResource(Res.string.label_username_handle), Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(vm::addPickedMember, enabled = !ui.busy && ui.lookup.isNotBlank()) {
                    Text(stringResource(Res.string.add))
                }
            }

            LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
                items(ui.picked, key = { it.id }) { member ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Avatar(member.displayName, member.avatarUrl)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(member.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "@${member.username}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton({ vm.removePickedMember(member.id) }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(Res.string.cd_remove_member),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            ui.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (ui.busy) SyncThread(ThreadState.Weaving, Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            Button(
                { vm.create(onCreated) },
                enabled = ui.canCreate,
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            ) { Text(stringResource(Res.string.action_create_group)) }
        }
    }
}

/**
 * The roster, the admin actions, and the identity editors.
 *
 * The roster is re-fetched on open by the ViewModel, so a local set drifted by a system-message
 * kind this device never received self-corrects the moment anyone looks.
 *
 * The admin actions are hidden, not disabled, for a non-admin: the server's guarded write is
 * the real gate and answers `422 admin_required` — deliberately distinguishable from the `404`
 * a non-participant gets, because the requester already holds the roster and their own role, so
 * there is nothing to conceal from them.
 */
@Composable
fun MemberListScreen(vm: MemberListViewModel, onBack: () -> Unit, onLeft: () -> Unit) {
    val ui by vm.ui.collectAsState()
    var newMember by remember { mutableStateOf("") }
    var title by remember(ui.title) { mutableStateOf(ui.title.orEmpty()) }
    // The report sheet's target, or null for closed. Held by the SCREEN rather than by the row,
    // for the reason `ConversationControls` holds the conversation's on the view model: a row's
    // own composition is inside a `LazyColumn` item and goes when it scrolls, which would tear
    // a sheet down mid-request. One at a time, so a second Report replaces the first.
    var reporting by remember { mutableStateOf<MemberRow?>(null) }

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(
                if (ui.memberCount == 1L) {
                    stringResource(Res.string.member_count_one)
                } else {
                    stringResource(Res.string.member_count_many, ui.memberCount)
                },
                onBack,
            ) {
                if (ui.busy) SyncThread(ThreadState.Weaving, Modifier.width(48.dp))
            }
            ui.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            if (ui.meCanEditInfo) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    AvatarControl(ui.title, ui.avatarUrl, enabled = !ui.busy, onPick = vm::uploadAvatar)
                    Spacer(Modifier.width(12.dp))
                    SkeinField(title, { title = it }, stringResource(Res.string.placeholder_group_name), Modifier.weight(1f))
                    IconButton({ vm.setTitle(title) }, enabled = !ui.busy) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = stringResource(Res.string.cd_save_group_name),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            }

            GroupDescriptionSection(ui.description, ui.meCanEditInfo, ui.busy, vm::setDescription)

            // Admin-only, whatever the edit-info flag says: these settings govern what members
            // may do, so members may not govern them.
            if (ui.meAdmin) {
                GroupPermissionsSection(ui.membersCanSend, ui.membersCanEditInfo, ui.busy, vm::setPermission)
                InviteLinkSection(ui, vm)
            }

            // Any current member may add, irrespective of role — only removal, role changes,
            // title and avatar are admin-only.
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                SkeinField(newMember, { newMember = it }, stringResource(Res.string.label_username_handle), Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                FilledTonalButton({
                    vm.addMember(newMember)
                    newMember = ""
                }, enabled = !ui.busy && newMember.isNotBlank()) { Text(stringResource(Res.string.add)) }
            }

            LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
                items(ui.rows, key = { it.userId }) { member ->
                    MemberLine(member, ui.meAdmin, ui.meId, ui.busy, vm) { reporting = member }
                }
            }

            // Leaving does NOT delete anything locally: the conversation goes when the next
            // delta names it in `removed`, which is the one path that also reaches this user's
            // other devices.
            TextButton({ vm.leave(onLeft) }, Modifier.padding(12.dp).align(Alignment.CenterHorizontally), enabled = !ui.busy) {
                Text(stringResource(Res.string.action_leave_group), color = MaterialTheme.colorScheme.error)
            }
        }
    }

    // The report sheet, the conversation's own sheet reused whole so a member reported from
    // here and a peer reported from a DM are offered the same reasons in the same order and
    // the same offer to block afterwards.
    reporting?.let { member ->
        ReportSheet(
            target = ReportTarget(userId = member.userId, name = member.displayName),
            onSubmit = { reason, note -> vm.report(member.userId, reason, note) },
            onBlock = { vm.block(member.userId) },
            onDismiss = { reporting = null },
        )
    }
}

/**
 * The group description.
 *
 * Editable in place for anyone the edit-info permission admits, and plain text for everyone
 * else — see the call site for why it is shown rather than hidden. The draft is `remember`ed on
 * the loaded value, so a description arriving with the roster seeds it and a local edit
 * survives recomposition; Save is the only thing that writes.
 */
@Composable
private fun GroupDescriptionSection(description: String?, canEdit: Boolean, busy: Boolean, onSave: (String) -> Unit) {
    var draft by remember(description) { mutableStateOf(description.orEmpty()) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            stringResource(Res.string.label_group_description),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (canEdit) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SkeinField(
                    draft,
                    { draft = it },
                    stringResource(Res.string.placeholder_group_description),
                    Modifier.weight(1f),
                )
                IconButton({ onSave(draft) }, enabled = !busy && draft != description.orEmpty()) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = stringResource(Res.string.action_save_description),
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
        } else {
            Text(
                description?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.empty_group_description),
                style = MaterialTheme.typography.bodyMedium,
                color = if (description.isNullOrBlank()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
    ListDivider()
}

/**
 * The two permission switches, admin-only.
 *
 * One call per setting, mirroring the server's one-setting-per-request rule — so a tap is one
 * request, one system message and one thing to undo, and there is no Apply button whose partial
 * failure would leave this screen disagreeing with the group.
 *
 * The sub-note under each states the CURRENT effect in words rather than naming the flag,
 * because "members can send: off" reads as a state while "only admins can send messages" reads
 * as a rule — and the rule is what the admin is deciding.
 */
@Composable
private fun GroupPermissionsSection(
    membersCanSend: Boolean,
    membersCanEditInfo: Boolean,
    busy: Boolean,
    onSet: (String, Boolean) -> Unit,
) {
    SettingsSectionLabel(stringResource(Res.string.section_permissions))

    PermissionRow(
        title = stringResource(Res.string.permission_send_messages),
        note = if (membersCanSend) {
            stringResource(Res.string.permission_all_members)
        } else {
            stringResource(Res.string.permission_admins_only)
        },
        checked = membersCanSend,
        enabled = !busy,
    ) { onSet(chat.skein.data.SystemEvent.MEMBERS_CAN_SEND, it) }

    PermissionRow(
        title = stringResource(Res.string.permission_edit_group_info),
        note = if (membersCanEditInfo) {
            stringResource(Res.string.permission_all_members)
        } else {
            stringResource(Res.string.permission_admins_only)
        },
        checked = membersCanEditInfo,
        enabled = !busy,
    ) { onSet(chat.skein.data.SystemEvent.MEMBERS_CAN_EDIT_INFO, it) }
}

@Composable
private fun PermissionRow(title: String, note: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
    ListDivider()
}

/**
 * The invite link, admin-only.
 *
 * The code is fetched ON DEMAND rather than with the roster, and that is the decision this
 * section is built around: it is a secret that admits anyone holding it, so a screen loading it
 * on every open would put it in memory for every admin who came to do something else.
 * [MemberListUi.inviteLoaded] separates "no link" from "not asked yet", so the row never claims
 * a group has no link when it simply has not looked.
 */
@Composable
private fun InviteLinkSection(ui: MemberListUi, vm: MemberListViewModel) {
    SettingsSectionLabel(stringResource(Res.string.section_invite_link))
    val clipboard = LocalClipboardManager.current

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            stringResource(Res.string.invite_link_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!ui.inviteLoaded) {
            TextButton({ vm.loadInvite() }, enabled = !ui.busy, modifier = Modifier.padding(top = 4.dp)) {
                Text(stringResource(Res.string.action_show_invite_link))
            }
        } else {
            // Null exactly when there is no code — the ONE test for "is there a link", so
            // Copy, Share and Revoke cannot disagree with the text above them about whether
            // one exists.
            val link = ui.inviteCode?.let { inviteLinkFor(ui.webUrl, it) }
            Text(
                link ?: stringResource(Res.string.invite_link_none),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 6.dp),
            )
            if (link != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ clipboard.setText(AnnotatedString(link)) }) {
                        Text(stringResource(Res.string.action_copy_link), style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton({ vm.shareLink(link) }) {
                        Text(stringResource(Res.string.action_share_link), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ vm.resetInvite() }, enabled = !ui.busy) {
                    Text(
                        if (ui.inviteCode == null) {
                            stringResource(Res.string.action_create_invite_link)
                        } else {
                            stringResource(Res.string.action_reset_invite_link)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (ui.inviteCode != null) {
                    TextButton({ vm.revokeInvite() }, enabled = !ui.busy) {
                        Text(
                            stringResource(Res.string.action_revoke_invite_link),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
    ListDivider()
}

/**
 * Whether the roster line for [memberId] draws Remove.
 *
 * Removal is admin-only, and self-removal is refused unconditionally: `RemoveMember` answers
 * `422 use_leave` before it opens a transaction, because leaving mints a different system
 * message and can trigger succession, so "Priya removed Priya" and "Priya left" stay
 * distinguishable. An admin's own line therefore drew a control that could only fail — the one
 * row the screen's own rule (an action the user cannot perform is hidden, not disabled) had
 * missed. Leave, at the foot of the screen, is the way out and is drawn for everybody.
 */
internal fun offersRemove(meAdmin: Boolean, meId: String, memberId: String): Boolean = meAdmin && memberId != meId

/** One roster line: spool avatar, name, Admin tag, and the admin-only controls. */
@Composable
private fun MemberLine(member: MemberRow, meAdmin: Boolean, meId: String, busy: Boolean, vm: MemberListViewModel, onReport: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val name = tombstoneName(member.deleted, member.displayName)
        Avatar(member.deleted, name, member.avatarUrl)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            member.about?.takeIf { it.isNotBlank() && !member.deleted }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (member.admin) TagChip(stringResource(Res.string.tag_admin), emphasis = true)
        }
        if (meAdmin && !member.deleted) {
            TextButton({ vm.setRole(member.userId, if (member.admin) ROLE_MEMBER else ROLE_ADMIN) }, enabled = !busy) {
                Text(
                    if (member.admin) stringResource(Res.string.action_demote) else stringResource(Res.string.action_promote),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        if (!member.deleted && offersRemove(meAdmin, meId, member.userId)) {
            IconButton({ vm.removeMember(member.userId) }, enabled = !busy) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(Res.string.cd_remove_member),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        /*
         * Report, on every row but the reader's own.
         *
         * An overflow rather than a fourth control on the line, because this row already
         * carries a name, an about line, a role chip, Promote/Demote and Remove, and a phone
         * that has to fit all six ends up fitting none. It is drawn for a plain member as well
         * as for an admin, unlike everything else on the right of this row: reporting is not an
         * administrative action, and a group where only admins may report abuse is a group
         * where the person being abused cannot.
         */
        if (member.userId != meId) {
            MemberOverflow(busy, onReport)
        }
    }
}

/** A member row's overflow — one entry today, and a menu anyway. */
@Composable
private fun MemberOverflow(busy: Boolean, onReport: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton({ menu = true }, enabled = !busy) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = stringResource(Res.string.cd_more_options),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text(stringResource(Res.string.action_report)) }, {
                menu = false
                onReport()
            })
        }
    }
}

private const val ROLE_ADMIN = "admin"
private const val ROLE_MEMBER = "member"

/**
 * The About field's text-field ceiling.
 *
 * The server's bound is the real one — 140 code points after trimming, plus the display name's
 * forbidden character set — and it is not duplicated here: this is a courtesy that stops a
 * user typing a paragraph the request will refuse, in the same shape the display name's
 * `take(50)` already takes, and not a second validator that could disagree with the one that
 * decides.
 */
private const val ABOUT_MAX = 140

/** The hub's three groups, in the order they are drawn. */
internal enum class HubGroup(val label: StringResource) {
    Yours(Res.string.settings_group_yours),
    Preferences(Res.string.settings_group_preferences),
    Account(Res.string.settings_group_account),
}

/** Every row of the hub, as a value — [PRIVACY_PAGE_ORDER]'s device applied one level up. */
internal enum class HubRow(val group: HubGroup, val title: StringResource, val description: StringResource, val icon: ImageVector) {
    Starred(HubGroup.Yours, Res.string.starred_messages, Res.string.settings_desc_starred, Icons.Filled.Star),
    Notifications(
        HubGroup.Preferences,
        Res.string.section_notifications,
        Res.string.settings_desc_notifications,
        Icons.Filled.Notifications,
    ),
    Privacy(HubGroup.Preferences, Res.string.section_privacy, Res.string.settings_desc_privacy, Icons.Filled.Lock),
    Chats(HubGroup.Preferences, Res.string.settings_chats, Res.string.settings_desc_chats, Icons.Filled.Wallpaper),
    Devices(
        HubGroup.Account,
        Res.string.settings_linked_devices,
        Res.string.settings_desc_devices,
        Icons.Filled.Devices,
    ),
    Help(HubGroup.Account, Res.string.settings_help, Res.string.settings_desc_help, Icons.AutoMirrored.Filled.HelpOutline),

    /**
     * Above [SignOut]: the privacy policy, opened directly rather than through a route of its
     * own — there is no in-app disclosure page left to reopen, only the same document the
     * sign-in line and the chat list's notice both link to. [Res.string.privacy_policy] is the
     * same key the web's settings row and pairing link use;
     * [Res.string.settings_desc_disclosure] stays as its description, because it is still true.
     */
    PrivacyPolicy(HubGroup.Account, Res.string.privacy_policy, Res.string.settings_desc_disclosure, Icons.Filled.Info),
    SignOut(
        HubGroup.Account,
        Res.string.action_sign_out,
        Res.string.settings_desc_sign_out,
        Icons.AutoMirrored.Filled.Logout,
    ),

    DeleteAccount(
        HubGroup.Account,
        Res.string.settings_delete_account,
        Res.string.settings_desc_delete_account,
        Icons.Filled.Delete,
    ),
}

/**
 * What the hub may say about Privacy without opening it — only the facts this device
 * has actually read, and only the ones that differ from the open default.
 */
internal fun privacyFacts(ui: SettingsUi): List<StringResource> = buildList {
    if (ui.readReceipts == false) add(Res.string.settings_summary_receipts_off)
    if (ui.presenceVisibility == PresenceVisibility.NOBODY) add(Res.string.settings_summary_last_seen_hidden)
    if (ui.pinArmed == true) add(Res.string.settings_summary_pin_on)
}

@Composable
fun SettingsScreen(
    vm: SettingsViewModel,
    onBack: () -> Unit,
    onOpenProfile: () -> Unit = {},
    onOpenStarred: () -> Unit = {},
    onOpenNotifications: () -> Unit = {},
    onOpenPrivacy: () -> Unit = {},
    onOpenChats: () -> Unit = {},
    onOpenDevices: () -> Unit = {},
    onOpenHelp: () -> Unit = {},
    /**
     * [HubRow.PrivacyPolicy] opens this directly through [LocalUriHandler] — there is no
     * in-app page left to navigate to, only the document itself.
     */
    policyUrl: String = "",
) {
    val ui by vm.ui.collectAsState()
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(Unit) { vm.refresh() }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmDeleteAccount by remember { mutableStateOf(false) }

    SettingsPage(stringResource(Res.string.settings), onBack, ui) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ProfileCard(ui, onOpenProfile)
            // The heading is emitted where the GROUP CHANGES rather than from a table of
            // groups-to-rows, which is the whole reason the order survives: this draws
            // `HubRow.entries` in declaration order and nothing else, so a row moved out of
            // its run cannot be quietly re-gathered under the right heading — it would draw a
            // second heading, visibly, and fail `SettingsHubOrderTest` before that.
            var drawn: HubGroup? = null
            HubRow.entries.forEach { row ->
                if (row.group != drawn) {
                    drawn = row.group
                    SettingsSectionLabel(stringResource(row.group.label))
                }
                HubRowView(row, ui) {
                    when (row) {
                        HubRow.Starred -> onOpenStarred()

                        HubRow.Notifications -> onOpenNotifications()

                        HubRow.Privacy -> onOpenPrivacy()

                        HubRow.Chats -> onOpenChats()

                        HubRow.Devices -> onOpenDevices()

                        HubRow.Help -> onOpenHelp()

                        // `runCatching`: Compose's Android handler throws when no activity
                        // will take the intent, and a tap that opens nothing beats a crash on
                        // the settings hub.
                        HubRow.PrivacyPolicy -> runCatching { uriHandler.openUri(policyUrl) }

                        HubRow.SignOut -> confirmSignOut = true

                        HubRow.DeleteAccount -> confirmDeleteAccount = true
                    }
                }
            }
        }
    }

    if (confirmSignOut) {
        SignOutDialog(
            onConfirm = {
                confirmSignOut = false
                vm.signOut()
            },
            onCancel = { confirmSignOut = false },
        )
    }

    if (confirmDeleteAccount) {
        DeleteAccountDialog(
            username = ui.username.orEmpty(),
            busy = ui.deletingAccount,
            error = ui.deleteAccountError,
            onConfirm = vm::deleteAccount,
            onCancel = { confirmDeleteAccount = false },
            onDismissError = vm::dismissDeleteAccountError,
        )
    }
}

/** One hub row, and the three places the hub can say something truer than a description. */
@Composable
private fun HubRowView(row: HubRow, ui: SettingsUi, onClick: () -> Unit) {
    val state = when (row) {
        HubRow.Notifications -> ui.pausedUntil?.let {
            stringResource(Res.string.settings_summary_paused, formatScheduledAt(it))
        }

        HubRow.Privacy -> privacyFacts(ui)
            .takeIf { it.isNotEmpty() }
            ?.map { stringResource(it) }
            ?.joinToString(SUMMARY_SEPARATOR)

        HubRow.Chats -> SkeinWallpapers.byId(ui.wallpaperDefault)?.label?.let { stringResource(it) }

        else -> null
    }
    SettingsRow(
        stringResource(row.title),
        icon = row.icon,
        subtitle = state ?: stringResource(row.description),
        // The count stays a trailing value rather than joining the subtitle, because it is a
        // different kind of fact: the subtitle describes the page, the count measures it. Its
        // null-is-unread rule is `SettingsCountTest`'s and is unchanged by the grouping.
        trailing = ui.devices
            ?.takeIf { row == HubRow.Devices }
            ?.let { stringResource(Res.string.settings_row_count, it.size) },
        danger = row == HubRow.SignOut || row == HubRow.DeleteAccount,
        onClick = onClick,
    )
}

/**
 * Between two facts on one summary line. A separator, so the two cannot read as one phrase.
 */
private const val SUMMARY_SEPARATOR = "  ·  "

@Composable
private fun SettingsPage(title: String, onBack: () -> Unit, ui: SettingsUi, content: @Composable ColumnScope.() -> Unit) {
    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(title, onBack) {
                if (ui.busy) SyncThread(ThreadState.Weaving, Modifier.width(48.dp))
            }
            ui.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            content()
        }
    }
}

/**
 * One navigation row: an icon, a title, a line under it, an optional trailing value, a divider.
 *
 * One composable for every row in the tree, which is the point rather than a convenience: the
 * flat page had rows built four different ways with three different vertical paddings, so tap
 * targets and text sizes drifted between neighbours. There is now one definition, and a change
 * to it lands on every row at once — which is what made adding an icon and a subtitle a change
 * to one function rather than to nine call sites.
 */
@Composable
private fun SettingsRow(
    title: String,
    icon: ImageVector? = null,
    subtitle: String? = null,
    trailing: String? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Tinted with the brand's indigo rather than left at content colour, because these are
        // the only icons in the application that are purely navigational: they carry no state
        // and duplicate the word beside them, so they exist to make the list scannable and a
        // grey glyph the same weight as the text does not do that.
        icon?.let {
            Icon(
                it,
                contentDescription = null,
                tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
            // One line, ellipsised. A summary that wraps changes the row's height with the
            // state it reports, so the row below would move when a setting changed — and the
            // rows in this list are learnt by position.
            subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    ListDivider()
}

/**
 * The hub's profile card: avatar, display name, `@username`, about.
 *
 * A summary that opens the editor, not the editor itself. The fields and their save live on
 * [ProfileScreen] because a keyboard opening over a list of navigation rows is a different
 * kind of page from the list — and because the card is the first thing on the hub, where a
 * text field would put a focus trap.
 *
 * Every value comes from the local `user` row, so it renders offline and a change made on
 * another device arrives here through the ordinary delta with no request of its own.
 */
@Composable
private fun ProfileCard(ui: SettingsUi, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(ui.displayName, ui.avatarUrl)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                ui.displayName.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ui.username?.let {
                Text(
                    "@$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // One line and ellipsised, and rendered as TEXT rather than as anything
            // interpreted — the same rule the member list applies to the same field.
            ui.about?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    ListDivider()
}

/**
 * Sign out asks first, and the copy says what it now does.
 *
 * It is a confirmation rather than a plain button because signing out revokes this device on
 * the server as well as clearing the credential — the device leaves every other device's list,
 * and coming back needs the emailed code again.
 */
@Composable
private fun SignOutDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(Res.string.sign_out_confirm_title)) },
        text = { Text(stringResource(Res.string.sign_out_confirm_body)) },
        confirmButton = {
            TextButton(onConfirm) {
                Text(stringResource(Res.string.action_sign_out), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onCancel) { Text(stringResource(Res.string.cancel)) } },
    )
}

/**
 * [DeleteAccountDialog]'s outside-tap/back guard, pulled out to a plain function so it is
 * provable without a Compose gesture at all: a busy dialog runs neither [onCancel] nor
 * anything else, and an idle one runs it exactly once.
 */
internal fun deleteDialogDismissRequest(busy: Boolean, onCancel: () -> Unit) {
    if (!busy) onCancel()
}

/**
 * Delete account — the one deletion confirmation in the product, opened from the settings hub's
 * own row.
 *
 * A typed confirmation rather than a two-button dialog: the confirm action stays disabled until
 * the field, trimmed and with one leading `@` removed, equals [username] ignoring case —
 * [chat.skein.data.matchesAccountConfirmation], the same rule the server applies to what is
 * actually sent. It names what SURVIVES as well as what does not, because a confirmation that
 * lets somebody expect a total erasure they will not get is worse than none.
 */
@Composable
internal fun DeleteAccountDialog(
    username: String,
    busy: Boolean,
    error: StringResource?,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    val confirmEnabled = !busy && matchesAccountConfirmation(typed, username)
    LaunchedEffect(Unit) { onDismissError() }
    AlertDialog(
        onDismissRequest = { deleteDialogDismissRequest(busy, onCancel) },
        title = { Text(stringResource(Res.string.delete_account_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(Res.string.delete_account_confirm_gone), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(Res.string.delete_account_confirm_stays), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(Res.string.delete_account_confirm_export), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    typed,
                    { typed = it },
                    label = { Text(stringResource(Res.string.delete_account_confirm_prompt, username)) },
                    singleLine = true,
                    enabled = !busy,
                    shape = RoundedCornerShape(14.dp),
                    // No autocorrect and no auto-capitalisation: the field takes an exact
                    // handle, and either would fight what the reader typed.
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    // A live region, the web's own `role="alert"` for the identical sentence:
                    // without it, a failed delete added text to the screen with no
                    // announcement at all for a screen-reader user.
                    Text(
                        stringResource(it),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
        confirmButton = {
            TextButton({ onConfirm(typed) }, enabled = confirmEnabled) {
                Text(stringResource(Res.string.settings_delete_account), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                {
                    onDismissError()
                    onCancel()
                },
                enabled = !busy,
            ) { Text(stringResource(Res.string.cancel)) }
        },
    )
}

/**
 * Settings > Profile: spool avatar, editable display name, immutable @username.
 *
 * The name field seeds from the local user row and re-seeds when a save (or a delta from
 * another device) changes it — `remember(ui.displayName)` — so the screen never shows a name
 * the store does not hold. Saving goes through the one profile endpoint; the check button is
 * enabled only when the text differs from what is already saved.
 */
@Composable
fun ProfileScreen(
    vm: SettingsViewModel,
    onBack: () -> Unit,
    /**
     * Handing the profile link to the platform's share sheet — `SettingsViewModel::shareLink`
     * at the one call site.
     *
     * Not nullable and not defaulted, and both halves of that are the point.
     */
    share: (String) -> Unit,
) {
    val ui by vm.ui.collectAsState()

    SettingsPage(stringResource(Res.string.section_profile), onBack, ui) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AvatarControl(ui.displayName, ui.avatarUrl, enabled = !ui.busy, onPick = vm::setAvatar, onClear = vm::clearAvatar)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                var name by remember(ui.displayName) { mutableStateOf(ui.displayName.orEmpty()) }
                var about by remember(ui.about) { mutableStateOf(ui.about.orEmpty()) }
                // One save carrying both fields: a second write would mean a second
                // `updated_at` bump and therefore two delta-eligibility events for one user
                // gesture. So the check enables on either field having changed, and blank about
                // is a clear rather than "leave it alone" — `SkeinApi.updateProfile` is where
                // that distinction is made to survive `explicitNulls = false`.
                val changed = name.trim() != ui.displayName || about.trim() != ui.about.orEmpty()
                val canSave = !ui.busy && name.isNotBlank() && changed
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SkeinField(name, { name = it.take(50) }, stringResource(Res.string.label_display_name), Modifier.weight(1f))
                    IconButton({ vm.saveProfile(name, about) }, enabled = canSave) {
                        Icon(
                            Icons.Filled.Check,
                            // Both fields, one request — so the label says profile and not
                            // name.
                            contentDescription = stringResource(Res.string.cd_save_profile),
                            // Explicit tint would defeat IconButton's disabled dimming, so the
                            // disabled state picks its own quiet colour.
                            tint = if (canSave) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            },
                        )
                    }
                }
                // Beside the display name and saved by the same check, because it is the same
                // write. A second save control here would be a second request for one gesture.
                SkeinField(about, { about = it.take(ABOUT_MAX) }, stringResource(Res.string.placeholder_about), Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        ui.username?.let { "@$it" } ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (ui.profileSaved) {
                        Spacer(Modifier.width(8.dp))
                        TagChip(stringResource(Res.string.tag_saved), emphasis = true)
                    }
                }
            }
        }

        /*
         * "My link and QR".
         *
         * Drawn only when both halves are known — the handle from the local user row, the host
         * from `/config` — because a link is a thing the reader gives to somebody else, and a
         * half-built one is worse than an absent one.
         */
        val handle = ui.username
        val web = ui.webUrl
        if (handle != null && web != null) {
            ListDivider()
            MyLinkRow(ProfileLinks.link(web, handle), vm, share)
        }
    }
}

/**
 * The row, and the sheet it opens: the QR, the link, Copy, and Share where the platform has
 * one.
 *
 * `ProfileLinks.link` builds it once and both the picture and the copyable text come from that
 * one value, so there is no way for the code somebody scans and the text somebody pastes to
 * disagree.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MyLinkRow(link: String, vm: SettingsViewModel, share: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    SettingsRow(stringResource(Res.string.my_link_and_qr)) { open = true }

    if (!open) return
    ModalBottomSheet(onDismissRequest = { open = false }) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(Res.string.my_link_and_qr), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(14.dp))

            val sizePx = with(LocalDensity.current) { QR_SIZE.roundToPx() }
            remember(link, sizePx) { vm.qrCode(link, sizePx) }?.let { code ->
                Image(
                    code,
                    contentDescription = stringResource(Res.string.cd_my_qr),
                    modifier = Modifier.size(QR_SIZE),
                )
                Spacer(Modifier.height(14.dp))
            }

            // The link itself, shown rather than merely copyable: a person reading it aloud or
            // typing it into another device is an ordinary way to pass a handle on, and it is
            // also the only way to check that Copy copied what it said it would.
            Text(
                link,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(14.dp))

            Button(
                onClick = { clipboard.setText(AnnotatedString(link)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(Res.string.action_copy_link)) }

            // Copy and Share, in that order and always both — the same pair, the same two
            // strings and the same seam as the group invite link in `InviteLinkSection`.
            TextButton(onClick = { share(link) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.action_share_link))
            }
        }
    }
}

/**
 * The drawn size of a profile QR: large enough to scan off a phone screen at arm's length.
 */
private val QR_SIZE = 220.dp

/** Settings > Notifications: pause all, and a door into the platform's own settings. */
@Composable
fun NotificationsScreen(vm: SettingsViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()

    SettingsPage(stringResource(Res.string.section_notifications), onBack, ui) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            val pausedUntil = ui.pausedUntil
            if (pausedUntil == null) {
                Text(stringResource(Res.string.notifications_pause_all), style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // `SilenceDurations.PRESETS` keeps its English labels for the notification
                    // CHANNEL vocabulary (no Compose context there); the three chips the user
                    // actually sees are resource-backed here, keyed by duration.
                    SilenceDurations.PRESETS.forEach { (_, durationMs) ->
                        val hours = durationMs / 3_600_000L
                        val label = stringResource(
                            when (hours) {
                                1L -> Res.string.pause_1_hour
                                8L -> Res.string.pause_8_hours
                                else -> Res.string.pause_24_hours
                            },
                        )
                        TextButton({ vm.pauseNotifications(durationMs) }) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(Res.string.notifications_paused), style = MaterialTheme.typography.bodyMedium)
                        // The end time, said the way every other instant in this app is said.
                        Text(
                            stringResource(Res.string.notifications_paused_until, formatScheduledAt(pausedUntil)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(vm::resumeNotifications) {
                        Text(stringResource(Res.string.action_resume), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            // Messages keep arriving either way, which is the sentence that separates this
            // from mute: a pause is about this handset's noise, never about whether the user
            // is reachable, and a reader who confuses the two mutes a conversation by mistake.
            Text(
                stringResource(Res.string.notifications_still_arrive),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ListDivider()
        Row(
            Modifier.fillMaxWidth()
                .clickable(onClick = vm::openNotificationChannelSettings)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.notifications_sounds_importance), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(Res.string.notifications_sounds_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Filled.Settings,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** The controls Privacy holds, and the order they are drawn in. */
internal enum class PrivacyControl { ReadReceipts, LastSeen, TwoStepPin, AppLock, Blocked, ForceRelay }

internal val PRIVACY_PAGE_ORDER = listOf(
    PrivacyControl.ReadReceipts,
    PrivacyControl.LastSeen,
    PrivacyControl.TwoStepPin,
    PrivacyControl.AppLock,
    PrivacyControl.Blocked,
    PrivacyControl.ForceRelay,
)

/**
 * Settings > Privacy: the four controls over what this account discloses, and the one over what
 * this HANDSET discloses while it calls.
 */
@Composable
fun PrivacyScreen(vm: SettingsViewModel, onBack: () -> Unit, onOpenBlocked: () -> Unit = {}, onOpenAppLock: () -> Unit = {}) {
    val ui by vm.ui.collectAsState()
    val blocked by vm.blocked.collectAsState()

    SettingsPage(stringResource(Res.string.section_privacy), onBack, ui) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            PRIVACY_PAGE_ORDER.forEach { control ->
                when (control) {
                    PrivacyControl.ReadReceipts -> ReadReceiptsRow(ui.readReceipts, vm::setReadReceipts)

                    PrivacyControl.LastSeen -> PresenceVisibilityRow(ui.presenceVisibility, vm::setPresenceVisibility)

                    PrivacyControl.TwoStepPin -> TwoStepPinRow(ui.pinArmed, ui.busy, vm::setPin, vm::clearPin)

                    PrivacyControl.AppLock -> AppLockPrivacyRow(onOpenAppLock)

                    PrivacyControl.Blocked -> SettingsRow(
                        stringResource(Res.string.settings_blocked_contacts),
                        trailing = blocked?.let { stringResource(Res.string.settings_row_count, it.size) },
                        onClick = onOpenBlocked,
                    )

                    PrivacyControl.ForceRelay -> {
                        SettingsSectionLabel(stringResource(Res.string.section_calls))
                        ForceRelayRow(ui.forceRelayCalls, vm::setForceRelayCalls)
                    }
                }
            }
        }
    }
}

/**
 * Settings > Privacy > Blocked contacts: the list, and unblock.
 *
 * The list is reconciled when Settings opens rather than on a schedule, which is where it
 * already happened: `refresh()` calls `blocks.refresh()`, and the flow this renders is the
 * local mirror, so the page paints offline and re-paints when a display name or avatar arrives
 * on a later delta.
 */
@Composable
fun BlockedScreen(vm: SettingsViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val blocked by vm.blocked.collectAsState()

    SettingsPage(stringResource(Res.string.settings_blocked_contacts), onBack, ui) {
        // `null` is "the mirror has not answered yet", and it draws NEITHER the list nor the
        // empty state: "You haven't blocked anyone" is a statement about the account, and a
        // page that makes it before reading is the same false claim the hub's "(0)" was.
        if (blocked?.isEmpty() == true) {
            Text(
                stringResource(Res.string.privacy_not_blocked_anyone),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            items(blocked.orEmpty(), key = { it.user_id }) { row -> BlockedLine(row, ui.busy, vm) }
        }
    }
}

/**
 * Settings > Chats: this device's default background, and nothing else yet.
 *
 * One row and a page anyway, because the tree is the same tree on every client and "Chats" is
 * where per-conversation presentation defaults belong. It is deliberately not part of Privacy:
 * a background reaches nobody, and filing it under Privacy would imply it were a disclosure
 * control.
 */
@Composable
fun ChatsScreen(vm: SettingsViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()

    SettingsPage(stringResource(Res.string.settings_chats), onBack, ui) {
        WallpaperDefaultRow(ui.wallpaperDefault, vm::setWallpaperDefault)
    }
}

/**
 * Settings > Linked devices: link one, list them, revoke them.
 *
 * The device list is the only way a user can notice a leaked token, so it is a first-class
 * screen rather than a debug affordance — and now literally a screen rather than the tail of a
 * longer one, so its length is nobody else's problem.
 */
@Composable
fun DevicesScreen(vm: SettingsViewModel, onBack: () -> Unit, onLinkDevice: () -> Unit = {}) {
    val ui by vm.ui.collectAsState()
    LaunchedEffect(Unit) { vm.refresh() }

    SettingsPage(stringResource(Res.string.settings_linked_devices), onBack, ui) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onLinkDevice).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.action_link_a_device),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text("+", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ListDivider()
        LazyColumn(Modifier.weight(1f)) {
            // `orEmpty()` because null means "not read", and the error line above already says
            // so — an empty list here is what a page that could not read draws, not a claim
            // that this account has no devices.
            items(ui.devices.orEmpty(), key = { it.id }) { device -> DeviceLine(device, vm) }
        }
    }
}

/** One device: name, "This device" when it is this one, when it was last seen, and Revoke. */
@Composable
private fun DeviceLine(device: WireDevice, vm: SettingsViewModel) {
    var confirmSignOut by remember { mutableStateOf(false) }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // `null` on purpose, and this is not a missed site. A device is not a subject with a
        // face: there is no avatar reference for a handset anywhere in the product and there
        // should not be one, so its monogram is a deliberate placeholder rather than an
        // unfinished one. Written down because the next reader, having just seen the other
        // three literal nulls plumbed, will otherwise read this one as the fourth that was
        // forgotten.
        Avatar(device.name ?: device.id, null)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    device.name ?: device.id,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (device.current) {
                    Spacer(Modifier.width(6.dp))
                    TagChip(stringResource(Res.string.tag_this_device), emphasis = true)
                }
            }
            // last_seen_at is the only way a user can notice a leaked token. Humanised through
            // the chat list's own stamp so "today" reads as a time and an old session reads as
            // a date — a leaked token is spotted by the date being wrong, not by parsing ISO
            // 8601.
            val seenAt = chat.skein.data.Timestamps.parseMillis(device.lastSeenAt)
            Text(
                if (seenAt != null) {
                    stringResource(
                        Res.string.last_seen_at,
                        listStampText(seenAt, remember { Clock.System.now().toEpochMilliseconds() }),
                    )
                } else {
                    stringResource(Res.string.last_seen_unknown)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton({ if (device.current) confirmSignOut = true else vm.revoke(device.id) }) {
            Text(
                stringResource(Res.string.action_revoke),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
    ListDivider()

    // The hub's own dialog, reused rather than reworded: this is the same act reached from a
    // second place, and a different sentence here would describe it as a different one.
    if (confirmSignOut) {
        SignOutDialog(
            onConfirm = {
                confirmSignOut = false
                vm.revoke(device.id)
            },
            onCancel = { confirmSignOut = false },
        )
    }
}

@Composable
fun HelpScreen(vm: SettingsViewModel, onBack: () -> Unit, onOpenAcknowledgements: () -> Unit = {}) {
    val ui by vm.ui.collectAsState()
    val updateState by vm.updateState.collectAsState()
    var note by remember { mutableStateOf("") }

    SettingsPage(stringResource(Res.string.settings_help), onBack, ui) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpenAcknowledgements).padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(Res.string.settings_acknowledgements),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
            }
            ListDivider()
            val available = (updateState as? UpdateState.Available)?.takeIf { vm.updateStartable(it) }
            Row(
                Modifier.fillMaxWidth()
                    .let { row -> available?.let { row.clickable { vm.startUpdate(it.downloadUrl) } } ?: row }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.help_version), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        vm.appVersion,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    /*
                     * The non-blocking half of the version check. Blocked is absent
                     * from this `when` on purpose: it is drawn over the whole app by
                     * `UpdateGate`, and a second copy of that message on a screen nobody can
                     * reach behind the overlay would be dead code that reads as live.
                     *
                     * Unknown says nothing at all, which is the `devices` rule again: "up to
                     * date" is a claim, and it may only be made when a server actually
                     * answered. An unreachable server leaves the row showing the version and
                     * asserting nothing about it.
                     */
                    when (updateState) {
                        is UpdateState.Available -> Text(
                            stringResource(Res.string.update_available),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary,
                        )

                        UpdateState.UpToDate -> Text(
                            stringResource(Res.string.update_up_to_date),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        UpdateState.Unknown, is UpdateState.Blocked -> Unit
                    }
                }
                available?.let { offer ->
                    TextButton({ vm.startUpdate(offer.downloadUrl) }) { Text(stringResource(Res.string.update_action)) }
                }
            }
            ListDivider()
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text(stringResource(Res.string.help_report_problem), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(Res.string.help_report_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                // Capped at the server's own 500, so the field cannot hold a note the request
                // would be refused for — the same courtesy the display name's `take(50)` is,
                // and not a second validator.
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(NOTE_MAX) },
                    placeholder = { Text(stringResource(Res.string.help_report_placeholder)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                val reportId = ui.reportId
                if (reportId == null) {
                    TextButton({ vm.reportProblem(note) }, enabled = !ui.busy && note.isNotBlank()) {
                        Text(stringResource(Res.string.action_send_report))
                    }
                } else {
                    Text(
                        stringResource(Res.string.help_report_sent, reportId.toString()),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }
}

/**
 * The note's ceiling, which is `ProblemReportController`'s `max:500` and not a second rule.
 */
private const val NOTE_MAX = 500

/**
 * Settings › Help › Acknowledgements: every LISTED sticker pack's credit — title, attribution
 * sentence, a licence link, and the licence text where the pack carries one — read from the
 * local catalog mirror (so this page opens offline, on [ConversationViewModel.stickerPacks]'s
 * own rule), with a best-effort refresh behind it.
 */
@Composable
fun AcknowledgementsScreen(vm: SettingsViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val packs by vm.stickerPacks.collectAsState()
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(Unit) { vm.refreshAcknowledgements() }

    SettingsPage(stringResource(Res.string.settings_acknowledgements), onBack, ui) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            packs.forEach { pack ->
                AcknowledgementEntry(
                    title = pack.title,
                    attribution = pack.attribution,
                    licenseUrl = pack.license_url,
                    licenseText = pack.license_text,
                    onOpenLicense = { url -> uriHandler.openUri(url) },
                )
            }
            AcknowledgementEntry(
                title = "Manrope",
                attribution = MANROPE_COPYRIGHT,
                licenseUrl = MANROPE_LICENSE_URL,
                licenseText = MANROPE_OFL_TEXT,
                onOpenLicense = { url -> uriHandler.openUri(url) },
            )
        }
    }
}

/**
 * One credited work: title, its attribution sentence, a link to the licence, and the licence
 * text itself where the entry carries one.
 */
@Composable
private fun AcknowledgementEntry(
    title: String,
    attribution: String?,
    licenseUrl: String?,
    licenseText: String?,
    onOpenLicense: (String) -> Unit,
) {
    if (attribution.isNullOrBlank()) return
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(attribution, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
        if (licenseUrl != null) {
            TextButton({ onOpenLicense(licenseUrl) }, modifier = Modifier.padding(top = 4.dp)) {
                Text(stringResource(Res.string.acknowledgements_licence))
            }
        }
        if (!licenseText.isNullOrBlank()) {
            Text(
                licenseText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
    ListDivider()
}

private const val MANROPE_COPYRIGHT = "Copyright 2019 The Manrope Project Authors (https://github.com/sharanda/manrope)"
private const val MANROPE_LICENSE_URL = "https://scripts.sil.org/OFL"

// The SIL Open Font License, Version 1.1 full text — verbatim, fetched from the canonical
// Google Fonts mirror (`google/fonts` `ofl/manrope/OFL.txt`), whose license BODY is the
// invariant OFL 1.1 text shared by every font under it regardless of that copy's own
// copyright header (the header above is this app's own embedded font's, read separately).
private const val MANROPE_OFL_TEXT = """SIL OPEN FONT LICENSE Version 1.1 - 26 February 2007

PREAMBLE
The goals of the Open Font License (OFL) are to stimulate worldwide
development of collaborative font projects, to support the font creation
efforts of academic and linguistic communities, and to provide a free and
open framework in which fonts may be shared and improved in partnership
with others.

The OFL allows the licensed fonts to be used, studied, modified and
redistributed freely as long as they are not sold by themselves. The
fonts, including any derivative works, can be bundled, embedded,
redistributed and/or sold with any software provided that any reserved
names are not used by derivative works. The fonts and derivatives,
however, cannot be released under any other type of license. The
requirement for fonts to remain under this license does not apply
to any document created using the fonts or their derivatives.

DEFINITIONS
"Font Software" refers to the set of files released by the Copyright
Holder(s) under this license and clearly marked as such. This may
include source files, build scripts and documentation.

"Reserved Font Name" refers to any names specified as such after the
copyright statement(s).

"Original Version" refers to the collection of Font Software components as
distributed by the Copyright Holder(s).

"Modified Version" refers to any derivative made by adding to, deleting,
or substituting -- in part or in whole -- any of the components of the
Original Version, by changing formats or by porting the Font Software to a
new environment.

"Author" refers to any designer, engineer, programmer, technical
writer or other person who contributed to the Font Software.

PERMISSION & CONDITIONS
Permission is hereby granted, free of charge, to any person obtaining
a copy of the Font Software, to use, study, copy, merge, embed, modify,
redistribute, and sell modified and unmodified copies of the Font
Software, subject to the following conditions:

1) Neither the Font Software nor any of its individual components,
in Original or Modified Versions, may be sold by itself.

2) Original or Modified Versions of the Font Software may be bundled,
redistributed and/or sold with any software, provided that each copy
contains the above copyright notice and this license. These can be
included either as stand-alone text files, human-readable headers or
in the appropriate machine-readable metadata fields within text or
binary files as long as those fields can be easily viewed by the user.

3) No Modified Version of the Font Software may use the Reserved Font
Name(s) unless explicit written permission is granted by the corresponding
Copyright Holder. This restriction only applies to the primary font name as
presented to the users.

4) The name(s) of the Copyright Holder(s) or the Author(s) of the Font
Software shall not be used to promote, endorse or advertise any
Modified Version, except to acknowledge the contribution(s) of the
Copyright Holder(s) and the Author(s) or with their explicit written
permission.

5) The Font Software, modified or unmodified, in part or in whole,
must be distributed entirely under this license, and must not be
distributed under any other license. The requirement for fonts to
remain under this license does not apply to any document created
using the Font Software.

TERMINATION
This license becomes null and void if any of the above conditions are
not met.

DISCLAIMER
THE FONT SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO ANY WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT
OF COPYRIGHT, PATENT, TRADEMARK, OR OTHER RIGHT. IN NO EVENT SHALL THE
COPYRIGHT HOLDER BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
INCLUDING ANY GENERAL, SPECIAL, INDIRECT, INCIDENTAL, OR CONSEQUENTIAL
DAMAGES, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF THE USE OR INABILITY TO USE THE FONT SOFTWARE OR FROM
OTHER DEALINGS IN THE FONT SOFTWARE."""

/** Scan or type a pairing code, then confirm it. */
@Composable
fun LinkDeviceScreen(
    vm: LinkDeviceViewModel,
    onBack: () -> Unit,
    onLinked: () -> Unit,
    warned: Boolean = false,
    /**
     * Where a scanned PROFILE QR goes.
     *
     * The scanner is pairing's, and it stays pairing's: this screen gained one outcome, not a
     * second purpose. A decoded string that is a profile link leaves here for the preview; a
     * pairing payload takes the path it has always taken, through `normalisePairingCode` and
     * the confirmation. Defaulted to a no-op so a host that has nowhere to send a profile
     * simply keeps the old behaviour.
     */
    onOpenUser: (String) -> Unit = {},
) {
    val ui by vm.ui.collectAsState()

    // The hand-back. One-shot on the flag rather than a callback from the ViewModel, so a
    // configuration change mid-confirm cannot deliver it twice.
    LaunchedEffect(ui.linked) { if (ui.linked) onLinked() }

    // The same one-shot shape for the same reason. The host pops this screen on the way to the
    // preview, so the flag dies with the ViewModel that set it.
    LaunchedEffect(ui.scannedUsername) { ui.scannedUsername?.let(onOpenUser) }

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.action_link_a_device), onBack)

            if (warned) LinkWarningBanner()

            Text(
                stringResource(Res.string.link_device_warning_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )

            LinkDeviceEntries(ui, vm)

            // One refusal, never which of the six. The transport case is a separate line
            // because "we could not reach the server" is not a statement about any code and
            // discloses nothing — see [LinkDeviceViewModel.confirm].
            if (ui.refused) {
                Text(
                    stringResource(Res.string.link_device_refused),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (ui.unreachable) {
                Text(
                    stringResource(Res.string.link_device_unreachable),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (ui.busy) SyncThread(ThreadState.Weaving, Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
    }

    ui.pending?.let { code -> LinkConfirmationDialog(code, ui.busy, vm::confirm, vm::cancel) }
}

/**
 * The scanner and the field, at equal weight.
 *
 * The scanner button is always present, including where [chat.skein.platform.CodeScanner] has
 * nothing behind it: a platform with no scanner answers "nothing was scanned" and the user is
 * already looking at the field, which is a better outcome than a control that vanishes on some
 * devices and leaves the screen's shape unexplained.
 */
@Composable
private fun LinkDeviceEntries(ui: LinkDeviceUi, vm: LinkDeviceViewModel) {
    Button(
        vm::scan,
        enabled = !ui.busy,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    ) { Text(stringResource(Res.string.action_scan_qr)) }

    Text(
        stringResource(Res.string.link_device_or_enter),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
    )

    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        SkeinField(ui.typed, vm::setTyped, stringResource(Res.string.placeholder_pairing_code), Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        FilledTonalButton(vm::submitTyped, enabled = !ui.busy && ui.typed.isNotBlank()) { Text(stringResource(Res.string.action_continue)) }
    }
}

@Composable
private fun LinkWarningBanner() {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            stringResource(Res.string.link_warning_banner),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(12.dp),
        )
    }
}

/**
 * The security control.
 *
 * The attack this exists for is social, not cryptographic: a victim persuaded to scan or type
 * an attacker's code satisfies every binding in the protocol, so the human step is the only
 * mitigation there is and it is designed rather than decorated.
 */
@Composable
private fun LinkConfirmationDialog(code: String, busy: Boolean, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(stringResource(Res.string.link_confirm_title)) },
        text = {
            Column {
                Text(stringResource(Res.string.link_confirm_body))
                Spacer(Modifier.height(12.dp))
                // Rendered as text, never as anything interpreted, and already reduced to the
                // code alphabet by `normalisePairingCode` before it reached this composable.
                Text(code, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(Res.string.link_confirm_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            FilledTonalButton(onCancel) { Text(stringResource(Res.string.cancel)) }
        },
        dismissButton = {
            TextButton(onConfirm, enabled = !busy) {
                Text(stringResource(Res.string.action_link_device), color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

/**
 * One row of Settings > Privacy > Blocked contacts: avatar, display name, Unblock.
 *
 * Rendered from the local mirror, so the list works offline and re-renders when a display name
 * or avatar arrives on a later delta. A blocked user this device holds no profile for shows the
 * monogram, which is the product's only placeholder — a block may name someone whose record has
 * not been carried here.
 */
@Composable
private fun BlockedLine(row: AllBlocks, busy: Boolean, vm: SettingsViewModel) {
    val deleted = row.deleted == 1L
    val name = tombstoneName(deleted, row.display_name?.ifBlank { null } ?: row.user_id)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(deleted, name, row.avatar_url)
        Spacer(Modifier.width(12.dp))
        Text(
            name,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // Clear, not toggle. Reversal is instant and needs nothing re-delivered: the
        // suppression of this user's avatar and about text was a presentation decision made by
        // this client from this list, so removing the row is the whole of the undo.
        TextButton({ vm.unblock(row.user_id) }, enabled = !busy) {
            Text(stringResource(Res.string.action_unblock), style = MaterialTheme.typography.labelMedium)
        }
    }
    ListDivider()
}

/**
 * Settings > Privacy: who may see when this user was last around.
 *
 * The setting is reciprocal: a user who hides their own presence also stops seeing everyone
 * else's. That is what stops the feature being purely extractive — without it the dominant
 * strategy is to hide and keep watching, and a presence system where everybody plays the
 * dominant strategy shows nothing to anyone while still being polled. But it is also the thing
 * users will experience as a bug before they understand it as a rule: they turn their own
 * presence off, and everybody appears to vanish.
 */
@Composable
private fun PresenceVisibilityRow(current: String?, onChoose: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(stringResource(Res.string.last_seen_and_online), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(Res.string.presence_visibility_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            listOf(
                PresenceVisibility.EVERYONE to stringResource(Res.string.presence_everyone),
                PresenceVisibility.NOBODY to stringResource(Res.string.presence_nobody),
            ).forEach { (value, label) ->
                TabChip(label, selected = current == value) { onChoose(value) }
                Spacer(Modifier.width(8.dp))
            }
        }
    }
    ListDivider()
}

/**
 * Lock or unlock this chat, extracted from the overflow for [PinStep]'s reason — the menu is
 * the other surface that grows one entry per feature.
 *
 * Rendered DISABLED with a hint rather than hidden on a device with no screen lock enrolled:
 * that is a state the user can fix, and a vanished affordance teaches them nothing. The
 * authentication happens inside the action, so the tap that locks is also the tap that proves
 * the locker can unlock.
 */
@Composable
internal fun ChatLockMenuItem(locked: Boolean, available: Boolean, onToggle: () -> Unit) {
    DropdownMenuItem(
        enabled = available,
        text = {
            Column {
                Text(
                    if (locked) {
                        stringResource(Res.string.action_unlock_chat)
                    } else {
                        stringResource(Res.string.action_lock_chat)
                    },
                )
                if (!available) {
                    Text(
                        stringResource(Res.string.locked_chats_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        onClick = onToggle,
    )
}

/**
 * The Archived destination row: the All tab's one way into the flat list behind it, and only
 * while there is something behind it — the caller owns that condition, because it is a fact
 * about the tab rather than about this row.
 *
 * Its own composable for [PinStep]'s reason, which the chat list reached first: it is the
 * surface every feature adds one row to, and [ChatListScreen] had grown past detekt's
 * `LongMethod` ceiling on exactly that. [LockedChatsRow] below already had this shape; this is
 * the row it was modelled on catching up.
 */
@Composable
private fun ArchivedChatsRow(unreadChats: Int, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(14.dp))
        Text(
            stringResource(Res.string.archived),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        if (unreadChats > 0) {
            Text(
                "$unreadChats",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
    ListDivider()
}

@Composable
private fun LockedChatsRow(count: Int, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(14.dp))
        Text(
            stringResource(Res.string.locked_chats),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            "$count",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ListDivider()
}

@Composable
private fun RequestsChatsRow(count: Long, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.MailOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
        Spacer(Modifier.width(14.dp))
        Text(
            stringResource(Res.string.message_requests),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            "$count",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ListDivider()
}

/**
 * The PIN step.
 *
 * Reached on `409 pin_required`, which is the server saying the emailed code was good and is
 * STILL ALIVE — so this step resubmits `ui.pendingCode` rather than asking for a fresh code,
 * and the second factor costs one screen instead of a second round trip through the mailbox.
 *
 * `ui.pinError` rather than the generic error line, because the three outcomes here are three
 * different instructions: enter it, that one was wrong, or wait. Six digits and digits only,
 * mirroring the code field above it and the server's own rule — the disabled button is the
 * whole of the local validation.
 *
 * Its own composable rather than a `when` arm, on the rule [SkeinApp]'s destination extensions
 * already follow: a screen that grows one arm per feature reaches detekt's `LongMethod`
 * ceiling, and extracting the arm is what keeps that ceiling meaningful instead of raised.
 */
@Composable
private fun ColumnScope.PinStep(ui: AuthUi, pin: String, onPinChange: (String) -> Unit, onVerify: () -> Unit, onBack: () -> Unit) {
    Text(
        stringResource(Res.string.auth_pin_notice),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(14.dp))
    OutlinedTextField(
        pin,
        onPinChange,
        label = { Text(stringResource(Res.string.label_pin)) },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        textStyle = MaterialTheme.typography.headlineMedium.copy(letterSpacing = 8.sp),
        /*
         * `NumberPassword`, matching the code field above: six digits and digits only, so a
         * QWERTY keyboard is the wrong tool twice over -- it hides the digits behind a
         * modifier key and invites the autocorrect that `onPinChange`'s own digit filter then
         * has to undo.
         */
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.NumberPassword,
            imeAction = ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { if (pin.length == CODE_LENGTH && !ui.busy) onVerify() }),
        modifier = Modifier.fillMaxWidth(),
    )
    ui.pinError?.let {
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(it),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Spacer(Modifier.height(14.dp))
    Button(
        onVerify,
        enabled = !ui.busy && pin.length == CODE_LENGTH,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.action_verify)) }
    Spacer(Modifier.height(4.dp))
    TextButton(onBack, enabled = !ui.busy) {
        Text(stringResource(Res.string.auth_change_email))
    }
}

/**
 * The locked chats.
 *
 * `LaunchedEffect(Unit)` asks once per visit, and the screen renders NOTHING until it is
 * answered. There is no `unlocked` flag in navigation state, no timestamp, and no repository
 * field: an unlock that could be stored is an unlock that could survive a process death, a
 * back-stack restore, or the phone being handed over — which is the entire threat. A visit is
 * this back-stack entry while the user has not left the app, held in memory in the entry's own
 * ViewModel against [chat.skein.AppContainer.departures]: Back from a chat opened here does not
 * ask again, and leaving the app ends the visit wherever the user is.
 */
@OptIn(ExperimentalComposeUiApi::class) // the common BackHandler, as AuthScreen's
@Composable
fun LockedChatsScreen(vm: ChatListViewModel, onBack: () -> Unit, onOpenConversation: (String) -> Unit) {
    val rows by vm.lockedRows.collectAsState()
    val ui by vm.ui.collectAsState()
    val selection by vm.selection.collectAsState()
    BackHandler(enabled = selection.isNotEmpty()) { vm.clearSelection() }
    DisposableEffect(Unit) { onDispose { vm.clearSelection() } }
    val departures by vm.departures.collectAsState()
    var unlocked by remember { mutableStateOf(vm.lockedVisitOpen()) }

    LaunchedEffect(Unit) {
        if (unlocked) return@LaunchedEffect
        if (vm.authenticateForLocked()) unlocked = true else onBack()
    }

    /*
     * The unlock does not survive the user leaving the app. Without this, backgrounding and
     * returning showed the locked list again with no prompt — the recents switcher hands the
     * phone over exactly as readily as the home screen does, and "leaving discards the unlock"
     * has to mean leaving the APP, not only leaving the screen. Popping rather than
     * re-prompting in place: the surface is only ever entered through an authentication, so
     * returning to the list behind it is the honest state. A trusted excursion is not leaving:
     * Android 10's PIN screen for Unlock chat stops the activity, and must not end the visit it
     * is part of.
     */
    LaunchedEffect(departures) {
        if (unlocked && !vm.lockedVisitOpen()) {
            unlocked = false
            onBack()
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val archiveWithUndo = rememberArchiveWithUndo(vm, snackbar)

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (selection.isEmpty()) {
                ScreenHeader(stringResource(Res.string.locked_chats), onBack)
            } else {
                ChatSelectionBar(vm, ui, rows.filter { it.id in selection }, archived = false, locked = true, archiveWithUndo)
            }

            if (!unlocked) return@Column

            Text(
                stringResource(Res.string.locked_chats_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.id }) { row ->
                    ChatRow(vm, ui, row, onOpenConversation, selection)
                    ListDivider()
                }
                if (rows.isEmpty()) {
                    item(key = "locked-empty") {
                        Text(
                            stringResource(Res.string.empty_locked_chats),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 64.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun RequestsScreen(vm: ChatListViewModel, onBack: () -> Unit, onOpenConversation: (String) -> Unit) {
    val rows by vm.requestRows.collectAsState()
    val ui by vm.ui.collectAsState()

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.message_requests), onBack)

            Text(
                stringResource(Res.string.message_requests_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.id }) { row ->
                    ChatRow(vm, ui, row, onOpenConversation)
                    ListDivider()
                }
                if (rows.isEmpty()) {
                    item(key = "requests-empty") {
                        Text(
                            stringResource(Res.string.empty_message_requests),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 64.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Settings > Privacy > Calls: force relay.
 *
 * [ReadReceiptsRow]'s shape exactly — title, one-sentence note, switch — because it is the same
 * kind of control and a second layout for it would be noise.
 */
@Composable
private fun ForceRelayRow(enabled: Boolean, onSet: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.force_relay_title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(Res.string.force_relay_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = enabled, onCheckedChange = onSet)
    }
    ListDivider()
}

/**
 * Settings > Privacy: read receipts.
 *
 * A switch rather than [PresenceVisibilityRow]'s two chips, and the difference is honest rather
 * than cosmetic: presence has a named domain the server stores as words, while this is a
 * boolean column. The note states the RECIPROCITY, because that is the part a user cannot
 * discover by using the control — turning receipts off also stops you seeing other people's,
 * and a switch that hid that would be selling half a trade.
 */
@Composable
private fun ReadReceiptsRow(enabled: Boolean?, onSet: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.read_receipts), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(Res.string.read_receipts_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = enabled == true, onCheckedChange = onSet, enabled = enabled != null)
    }
    ListDivider()
}

/**
 * Settings > Privacy: the two-step PIN.
 *
 * The row states whether a PIN is armed and opens a dialog to set, change or turn one off.
 */
@Composable
private fun TwoStepPinRow(armed: Boolean?, busy: Boolean, onSet: (String) -> Unit, onClear: () -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }

    Row(
        Modifier.fillMaxWidth().clickable { dialog = true }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            // Named "Two-step PIN" on the row itself: the App lock row beneath it says "App
            // lock", and the App lock page tells the owner its PIN "is not your Two-step PIN"
            // — so that name must be one the owner can find here.
            Text(stringResource(Res.string.section_two_step_pin), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(Res.string.two_step_pin_title),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            if (armed == true) stringResource(Res.string.two_step_on) else stringResource(Res.string.two_step_off),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ListDivider()

    if (dialog) {
        AlertDialog(
            onDismissRequest = {
                dialog = false
                pin = ""
            },
            title = { Text(stringResource(Res.string.two_step_pin_title)) },
            text = {
                Column {
                    Text(stringResource(Res.string.two_step_pin_note), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    SkeinField(
                        pin,
                        // Digits only and six at most: the field cannot hold a value the
                        // server would refuse, so the disabled button is the whole validation.
                        { pin = it.filter { c -> c.isDigit() }.take(6) },
                        stringResource(Res.string.label_six_digit_pin),
                        Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton({
                    onSet(pin)
                    dialog = false
                    pin = ""
                }, enabled = !busy && pin.length == 6) {
                    Text(stringResource(Res.string.done))
                }
            },
            dismissButton = {
                Row {
                    if (armed == true) {
                        TextButton({
                            onClear()
                            dialog = false
                            pin = ""
                        }, enabled = !busy) {
                            Text(stringResource(Res.string.action_turn_off_pin), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    TextButton({
                        dialog = false
                        pin = ""
                    }) { Text(stringResource(Res.string.cancel)) }
                }
            },
        )
    }
}

/**
 * Settings > Privacy: the App lock row — a plain navigation row to [AppLockScreen],
 * [SettingsRow]'s own shape (a title, a one-line subtitle, no trailing value), the same as
 * "Chats" or "Help" on the hub.
 *
 * Deliberately no trailing "On"/"Off" label.
 */
@Composable
private fun AppLockPrivacyRow(onOpen: () -> Unit) {
    SettingsRow(
        stringResource(Res.string.settings_app_lock),
        subtitle = stringResource(Res.string.settings_desc_app_lock),
        onClick = onOpen,
    )
}

/**
 * Settings > Privacy > App lock — the page itself.
 *
 * [AppLockUi.decoySession] follows the session open now, and this composable branches on
 * nothing else to decide what a decoy session may see. The real session's rows this page must
 * never draw for a decoy are gated in exactly one place, [AppLockUi.decoySession] itself.
 */
@Composable
fun AppLockScreen(vm: AppLockViewModel, onBack: () -> Unit) {
    val ui by vm.ui.collectAsState()
    // True about changes made while it was away: every time the page is started — back from
    // the phone's Settings, or composed again after an unlock — it re-probes the key and
    // re-reads its rows. ON_START, not ON_RESUME: the phone's Settings stops the app, and a
    // started page is a visible one.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { vm.onVisible() }
    // A live countdown, cleared at zero: the deadline is held, and what is left of it is read
    // once a second.
    var lockedOutFor by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(ui.lockedOutUntil) {
        do {
            lockedOutFor = vm.lockoutRemainingMillis()
            if (lockedOutFor != null) delay(LOCKOUT_TICK_MS)
        } while (lockedOutFor != null)
    }

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.settings_app_lock), onBack) {
                if (ui.busy) SyncThread(ThreadState.Weaving, Modifier.width(48.dp))
            }
            ui.error?.let { AppLockPageLine(stringResource(it), error = true) }
            // Announced once, as a duration — never re-read every second.
            lockedOutFor?.let { left ->
                LockoutCountdown(
                    remaining = left,
                    startedWith = ui.lockedOutMillis ?: left,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            // A change that worked says so, in both sessions alike.
            ui.done?.let { AppLockPageLine(stringResource(it), emphasis = true, live = true) }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                val rows = appLockRows(ui)
                rows.forEach { row -> AppLockPageRow(row, ui, vm, showReset = AppLockRow.FingerprintReset in rows) }
            }
        }
    }
}

/**
 * Everything the App lock page draws, one entry per row or line. [appLockRows] decides which
 * appear and in what order, and the page draws exactly that list — so a JVM test reads the
 * page the owner sees, in either session, with no Compose rig.
 */
internal enum class AppLockRow {
    /** `app_lock_not_two_step`, the first line in both sessions. */
    NotTwoStep,
    TurnOn,
    ChangePin,
    Timeout,

    /** The row, with [appLockFingerprintLine] beneath its title. */
    Fingerprint,

    /** `app_lock_fingerprint_reset`, beneath the fingerprint row. */
    FingerprintReset,
    SecondPin,
    RemoveSecondPin,

    /** The one-time line that ends adding a second PIN while the finger opens the chats. */
    SecondPinNotice,
    FingerprintOpens,
    TurnOff,

    /** `app_lock_recommend_pin`, while the Two-step PIN is not known to be on. */
    RecommendTwoStep,
}

internal fun appLockRows(ui: AppLockUi): List<AppLockRow> = buildList {
    add(AppLockRow.NotTwoStep)
    val armed = ui.armed ?: return@buildList
    if (!armed) {
        add(AppLockRow.TurnOn)
    } else {
        add(AppLockRow.ChangePin)
        add(AppLockRow.Timeout)
        val fingerprintOn = ui.fingerprintTarget != null
        // While the re-read is running, the fingerprint rows are left out rather than drawn
        // from facts that may have changed: nothing stale to tap.
        val fingerprintKnown = !ui.fingerprintSettling
        if (fingerprintKnown && (ui.biometricAvailability != AppLockBiometricAvailability.NoHardware || fingerprintOn)) {
            add(AppLockRow.Fingerprint)
            if (ui.fingerprintReset) add(AppLockRow.FingerprintReset)
        }
        if (!ui.decoySession) {
            add(AppLockRow.SecondPin)
            if (ui.hasDecoy) add(AppLockRow.RemoveSecondPin)
            if (ui.notice != null) add(AppLockRow.SecondPinNotice)
            if (fingerprintKnown && fingerprintOn && ui.hasDecoy) add(AppLockRow.FingerprintOpens)
            add(AppLockRow.TurnOff)
        }
    }
    if (ui.twoStepPinArmed != true) add(AppLockRow.RecommendTwoStep)
}

/**
 * Why Done stays grey on a "choose a PIN" dialog: both entries complete and different. Nothing
 * while either is still being typed.
 */
internal fun appLockNewPinError(new: String, confirm: String): StringResource? =
    Res.string.app_lock_mismatch.takeIf { new.length == CODE_LENGTH && confirm.length == CODE_LENGTH && new != confirm }

internal fun appLockFingerprintLine(ui: AppLockUi): StringResource = if (ui.biometricAvailability == AppLockBiometricAvailability.Ready) {
    Res.string.app_lock_fingerprint_note
} else {
    Res.string.app_lock_fingerprint_unavailable
}

@Composable
private fun AppLockPageRow(row: AppLockRow, ui: AppLockUi, vm: AppLockViewModel, showReset: Boolean) {
    when (row) {
        AppLockRow.NotTwoStep -> AppLockPageLine(stringResource(Res.string.app_lock_not_two_step))

        AppLockRow.TurnOn -> AppLockTurnOnRow(ui.busy, vm::turnOn)

        AppLockRow.ChangePin -> AppLockChangePinRow(ui.busy, vm::changePin)

        AppLockRow.Timeout -> AppLockTimeoutRow(ui.relockTimeoutMillis, ui.busy, vm::setRelockTimeout)

        AppLockRow.Fingerprint -> AppLockFingerprintRow(ui, showReset, vm::enableFingerprint, vm::disableFingerprint)

        // Drawn by the fingerprint row itself, above its divider.
        AppLockRow.FingerprintReset -> Unit

        AppLockRow.SecondPin -> AppLockSecondPinRow(ui.hasDecoy, ui.busy, vm::setSecondPin)

        AppLockRow.RemoveSecondPin -> AppLockRemoveSecondPinRow(ui.fingerprintTarget == AppLockSlot.Decoy, ui.busy, vm::removeSecondPin)

        AppLockRow.SecondPinNotice -> ui.notice?.let { AppLockPageLine(stringResource(it), emphasis = true) }

        AppLockRow.FingerprintOpens -> AppLockFingerprintOpensRow(ui.fingerprintTarget, ui.busy, vm::setFingerprintTarget)

        AppLockRow.TurnOff -> AppLockTurnOffRow(ui.busy, vm::turnOffLock)

        AppLockRow.RecommendTwoStep -> AppLockPageLine(stringResource(Res.string.app_lock_recommend_pin))
    }
}

/** One line of text on the App lock page: the explanations, the notice, the error. */
@Composable
private fun AppLockPageLine(text: String, error: Boolean = false, emphasis: Boolean = false, live: Boolean = error) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = when {
            error -> MaterialTheme.colorScheme.error
            emphasis -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).let {
            if (live) it.semantics { liveRegion = LiveRegionMode.Polite } else it
        },
    )
}

/**
 * The dialog every App lock row opens: [fields] (the row's own inputs), then — unless
 * [needsCurrent] is false — the current PIN, which every change on this page re-authenticates
 * with. The digits live in `remember` and are dropped whenever the dialog closes.
 */
@Composable
private fun AppLockDialog(
    title: String,
    confirmLabel: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (current: String) -> Unit,
    needsCurrent: Boolean = true,
    ready: Boolean = true,
    destructive: Boolean = false,
    // The PIN changes ask for the current PIN first, then the new one twice; a choice
    // (timeout, what a finger opens) comes before it.
    currentFirst: Boolean = false,
    explanation: String? = null,
    fields: @Composable ColumnScope.() -> Unit = {},
) {
    var current by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                explanation?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                }
                val currentField: @Composable () -> Unit = {
                    AppLockPinField(current, { current = it }, stringResource(Res.string.app_lock_current), Modifier.fillMaxWidth())
                }
                if (needsCurrent && currentFirst) {
                    currentField()
                    Spacer(Modifier.height(8.dp))
                }
                fields()
                if (needsCurrent && !currentFirst) {
                    Spacer(Modifier.height(8.dp))
                    currentField()
                }
            }
        },
        confirmButton = {
            val enabled = !busy && ready && (!needsCurrent || current.length == CODE_LENGTH)
            TextButton({ onConfirm(current) }, enabled = enabled) {
                // The warning colour only while it can be pressed.
                Text(confirmLabel, color = if (destructive && enabled) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** A new PIN entered twice: the pair every "choose a PIN" dialog on this page asks for. */
@Composable
private fun ColumnScope.NewPinFields(new: String, onNew: (String) -> Unit, confirm: String, onConfirm: (String) -> Unit) {
    AppLockPinField(new, onNew, stringResource(Res.string.app_lock_choose), Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    AppLockPinField(
        confirm,
        onConfirm,
        stringResource(Res.string.app_lock_confirm),
        Modifier.fillMaxWidth(),
        // Why Done stays grey, once both entries are complete.
        error = appLockNewPinError(new, confirm)?.let { stringResource(it) },
    )
}

/**
 * "Turn on app lock" — the one row with no CURRENT PIN to re-authenticate against, because
 * nothing is armed yet. The two entries must match before the button enables.
 */
@Composable
private fun AppLockTurnOnRow(busy: Boolean, onTurnOn: (String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    var pin by remember(dialog) { mutableStateOf("") }
    var confirm by remember(dialog) { mutableStateOf("") }

    SettingsRow(stringResource(Res.string.app_lock_turn_on), onClick = { dialog = true })

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_turn_on),
            confirmLabel = stringResource(Res.string.done),
            busy = busy,
            needsCurrent = false,
            ready = pin.length == CODE_LENGTH && pin == confirm,
            onDismiss = { dialog = false },
            onConfirm = {
                onTurnOn(pin)
                dialog = false
            },
        ) { NewPinFields(pin, { pin = it }, confirm, { confirm = it }) }
    }
}

/**
 * "Change app lock PIN" — both sessions; [AppLockViewModel.changePin] itself picks the slot
 * from the session open now, so this row and its dialog are identical either way.
 */
@Composable
private fun AppLockChangePinRow(busy: Boolean, onChange: (current: String, new: String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    var new by remember(dialog) { mutableStateOf("") }
    var confirm by remember(dialog) { mutableStateOf("") }

    SettingsRow(stringResource(Res.string.app_lock_change), onClick = { dialog = true })

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_change),
            confirmLabel = stringResource(Res.string.done),
            busy = busy,
            ready = new.length == CODE_LENGTH && new == confirm,
            currentFirst = true,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onChange(current, new)
                dialog = false
            },
        ) { NewPinFields(new, { new = it }, confirm, { confirm = it }) }
    }
}

/**
 * "Lock the app" — one handset value, identical in both sessions, behind the
 * re-authentication: a timeout changed with no PIN would let anyone holding an open session
 * turn the relock off. Each option is one TalkBack stop, its whole row.
 */
@Composable
private fun AppLockTimeoutRow(currentMillis: Long, busy: Boolean, onSet: (current: String, raw: String?) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    var choice by remember(dialog, currentMillis) { mutableStateOf(currentMillis) }
    val options = listOf(
        0L to Res.string.app_lock_timeout_immediately,
        RELOCK_1_MIN_MS to Res.string.app_lock_timeout_1min,
        RELOCK_5_MIN_MS to Res.string.app_lock_timeout_5min,
    )

    Row(
        Modifier.fillMaxWidth().clickable { dialog = true }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(Res.string.app_lock_timeout_title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(
            stringResource(options.firstOrNull { it.first == currentMillis }?.second ?: Res.string.app_lock_timeout_immediately),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ListDivider()

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_timeout_title),
            confirmLabel = stringResource(Res.string.done),
            busy = busy,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onSet(
                    current,
                    when (choice) {
                        RELOCK_1_MIN_MS -> "1m"
                        RELOCK_5_MIN_MS -> "5m"
                        else -> null
                    },
                )
                dialog = false
            },
        ) {
            options.forEach { (millis, text) -> AppLockRadioRow(stringResource(text), choice == millis) { choice = millis } }
        }
    }
}

/**
 * One option of a choice on this page: the whole row is the radio button, one TalkBack stop
 * that reads its label and its state together.
 */
@Composable
private fun AppLockRadioRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

private const val RELOCK_1_MIN_MS = 60_000L
private const val RELOCK_5_MIN_MS = 300_000L
private const val LOCKOUT_TICK_MS = 1_000L

/**
 * "Unlock with fingerprint" — both sessions, the handset's true on/off state either way.
 * [AppLockBiometricAvailability.NoneSaved] renders disabled with
 * [Res.string.app_lock_fingerprint_unavailable]; [appLockRows] omits the row on a phone with
 * no strong sensor ([AppLockBiometricAvailability.NoHardware]), because no owner action can
 * make either line true — unless it is still on, which must always be possible to turn off.
 * The reset line shows beneath it after a change to the phone's saved fingerprints turned it
 * off. The whole row is the switch, one TalkBack stop, and its dialog says what it does: it
 * never offers to turn the whole lock on or off.
 */
@Composable
private fun AppLockFingerprintRow(
    ui: AppLockUi,
    showReset: Boolean,
    onEnable: (current: String, target: AppLockSlot) -> Unit,
    onDisable: (current: String) -> Unit,
) {
    val on = ui.fingerprintTarget != null
    var dialog by remember { mutableStateOf(false) }
    val available = ui.biometricAvailability == AppLockBiometricAvailability.Ready

    Column {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(value = on, enabled = available || on, role = Role.Switch) { dialog = true }
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.app_lock_fingerprint), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(appLockFingerprintLine(ui)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = on, onCheckedChange = null, enabled = available || on)
        }
        if (showReset) AppLockPageLine(stringResource(Res.string.app_lock_fingerprint_reset), error = true)
        ListDivider()
    }

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_fingerprint),
            confirmLabel = stringResource(Res.string.done),
            busy = ui.busy,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                if (on) onDisable(current) else onEnable(current, if (ui.decoySession) AppLockSlot.Decoy else AppLockSlot.Real)
                dialog = false
            },
        )
    }
}

/**
 * "Add a second PIN" / "Change the second PIN" — one row and one dialog either way,
 * [AppLockViewModel.setSecondPin]'s own reason. Real session only.
 */
@Composable
private fun AppLockSecondPinRow(hasDecoy: Boolean, busy: Boolean, onSet: (current: String, decoy: String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    var new by remember(dialog) { mutableStateOf("") }
    var confirm by remember(dialog) { mutableStateOf("") }
    val title = stringResource(if (hasDecoy) Res.string.app_lock_second_change else Res.string.app_lock_second_add)

    SettingsRow(title, subtitle = stringResource(Res.string.app_lock_second_explain), onClick = { dialog = true })

    if (dialog) {
        AppLockDialog(
            title = title,
            confirmLabel = stringResource(Res.string.done),
            busy = busy,
            ready = new.length == CODE_LENGTH && new == confirm,
            currentFirst = true,
            explanation = stringResource(Res.string.app_lock_second_explain),
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onSet(current, new)
                dialog = false
            },
        ) { NewPinFields(new, { new = it }, confirm, { confirm = it }) }
    }
}

/**
 * "Remove the second PIN" — real session only, shown once a second PIN exists. When the finger
 * opens the app with no chats, the confirmation says it turns off too — said here, before the
 * tap that does it.
 */
@Composable
private fun AppLockRemoveSecondPinRow(fingerprintOpensDecoy: Boolean, busy: Boolean, onRemove: (current: String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }

    SettingsRow(stringResource(Res.string.app_lock_second_remove), onClick = { dialog = true })

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_second_remove),
            confirmLabel = stringResource(Res.string.app_lock_second_remove),
            busy = busy,
            destructive = true,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onRemove(current)
                dialog = false
            },
        ) {
            if (fingerprintOpensDecoy) {
                Text(
                    stringResource(Res.string.app_lock_second_remove_fingerprint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * "Fingerprint opens" — real session only, while fingerprint unlock is on AND a second PIN
 * exists. Retargeting needs no fresh touch of the sensor, only this page's own
 * re-authentication.
 */
@Composable
private fun AppLockFingerprintOpensRow(target: AppLockSlot?, busy: Boolean, onSet: (current: String, target: AppLockSlot) -> Unit) {
    var dialog by remember { mutableStateOf(false) }
    // The choice made INSIDE the dialog, before it is submitted — a separate value from
    // [target] so tapping the other option does not retarget until the PIN is confirmed.
    var chosen by remember(dialog) { mutableStateOf(target ?: AppLockSlot.Real) }

    SettingsRow(
        stringResource(Res.string.app_lock_fingerprint_opens),
        subtitle = stringResource(
            if (target == AppLockSlot.Decoy) Res.string.app_lock_fingerprint_opens_empty else Res.string.app_lock_fingerprint_opens_chats,
        ),
        onClick = { dialog = true },
    )

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_fingerprint_opens),
            confirmLabel = stringResource(Res.string.done),
            busy = busy,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onSet(current, chosen)
                dialog = false
            },
        ) {
            Text(stringResource(Res.string.app_lock_fingerprint_opens_note), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            listOf(
                AppLockSlot.Real to Res.string.app_lock_fingerprint_opens_chats,
                AppLockSlot.Decoy to Res.string.app_lock_fingerprint_opens_empty,
            ).forEach { (slot, text) -> AppLockRadioRow(stringResource(text), chosen == slot) { chosen = slot } }
        }
    }
}

/**
 * "Turn off app lock" — real session only; there is no route to this action from inside the
 * decoy it would be turning off.
 */
@Composable
private fun AppLockTurnOffRow(busy: Boolean, onTurnOff: (current: String) -> Unit) {
    var dialog by remember { mutableStateOf(false) }

    SettingsRow(stringResource(Res.string.app_lock_turn_off), onClick = { dialog = true })

    if (dialog) {
        AppLockDialog(
            title = stringResource(Res.string.app_lock_turn_off),
            confirmLabel = stringResource(Res.string.app_lock_turn_off),
            busy = busy,
            destructive = true,
            onDismiss = { dialog = false },
            onConfirm = { current ->
                onTurnOff(current)
                dialog = false
            },
        )
    }
}

/** Settings > Chats: the global background default. */
@Composable
private fun WallpaperDefaultRow(selectedId: String?, onPick: (String?) -> Unit) {
    var sheet by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { sheet = true }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.wallpaper_chat_title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(Res.string.wallpaper_default_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            SkeinWallpapers.byId(selectedId)?.label?.let { stringResource(it) } ?: stringResource(Res.string.wallpaper_none),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    ListDivider()
    if (sheet) {
        WallpaperSheet(
            title = stringResource(Res.string.wallpaper_default_title),
            note = stringResource(Res.string.wallpaper_note),
            selectedId = selectedId,
            onPick = onPick,
        ) { sheet = false }
    }
}

/**
 * Quiet section divider text — the grouping device for a surface that holds more than one
 * subject.
 */
@Composable
private fun SettingsSectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp).semantics { heading() },
    )
}

@Composable
private fun StoryStrip(vm: ChatListViewModel) {
    LaunchedEffect(Unit) { vm.refreshStories() }
    val snapshot by vm.stories.collectAsState()
    var composeOpen by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<StoryViewing?>(null) }

    val mine = snapshot?.mine.orEmpty()
    val peers = snapshot?.peers.orEmpty()

    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        StoryRing(
            title = stringResource(Res.string.story_mine),
            avatarUrl = null,
            unviewed = false,
            hasStories = mine.isNotEmpty(),
            plus = true,
        ) {
            if (mine.isEmpty()) composeOpen = true else viewing = StoryViewing(stringResource = true, stories = mine, isMine = true)
        }
        peers.forEach { peer ->
            StoryRing(
                title = peer.user.displayName.orEmpty(),
                avatarUrl = peer.user.avatarUrl,
                unviewed = peer.stories.any { !it.viewed },
                hasStories = true,
                plus = false,
            ) { viewing = StoryViewing(title = peer.user.displayName.orEmpty(), stories = peer.stories, isMine = false) }
        }
    }

    if (composeOpen) StoryComposeSheet(vm) { composeOpen = false }

    viewing?.let { open ->
        StoryViewer(
            vm = vm,
            title = if (open.stringResource) stringResource(Res.string.story_mine) else open.title,
            stories = open.stories,
            isMine = open.isMine,
            onCompose = {
                viewing = null
                composeOpen = true
            },
        ) { viewing = null }
    }
}

/** What the viewer is currently open on; `stringResource` marks the my-status title. */
private data class StoryViewing(
    val title: String = "",
    val stringResource: Boolean = false,
    val stories: List<WireStory>,
    val isMine: Boolean,
)

@Composable
private fun StoryRing(title: String, avatarUrl: String?, unviewed: Boolean, hasStories: Boolean, plus: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        Box(contentAlignment = Alignment.BottomEnd) {
            Box(
                Modifier.border(
                    width = if (hasStories) 2.5.dp else 1.dp,
                    color = when {
                        unviewed -> MaterialTheme.colorScheme.secondary
                        hasStories -> MaterialTheme.colorScheme.outline
                        else -> MaterialTheme.colorScheme.outlineVariant
                    },
                    shape = CircleShape,
                ).padding(3.dp),
            ) {
                Avatar(title, avatarUrl)
            }
            if (plus) {
                Box(
                    Modifier.size(18.dp).clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("+", color = MaterialTheme.colorScheme.onSecondary, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            title,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 64.dp),
        )
    }
}

/** The curated text-story palette: ids on the wire, colours owned HERE. */
private val STORY_PALETTES = listOf(
    Color(0xFF264653), Color(0xFF2A9D8F), Color(0xFFE9C46A), Color(0xFFF4A261),
    Color(0xFFE76F51), Color(0xFF606C38), Color(0xFF283618), Color(0xFF7209B7),
    Color(0xFF3A0CA3), Color(0xFF4361EE), Color(0xFFB5179E), Color(0xFF495057),
)

private fun storyPalette(id: Int?): Color = STORY_PALETTES.getOrElse(id ?: 0) { STORY_PALETTES[0] }

/**
 * The full-screen viewer: progress ticks, tap zones (left back, right forward, last one
 * closes), 5-second auto-advance, and on my own stories the viewers count and the early delete.
 * Every displayed story is marked viewed the moment it fronts — the VIEWER'S fact, sent
 * best-effort.
 */
@Composable
private fun StoryViewer(
    vm: ChatListViewModel,
    title: String,
    stories: List<WireStory>,
    isMine: Boolean,
    onCompose: () -> Unit,
    onDismiss: () -> Unit,
) {
    var index by remember { mutableStateOf(0) }
    var viewersOpen by remember { mutableStateOf(false) }
    val story = stories.getOrNull(index) ?: run {
        onDismiss()
        return
    }

    var image by remember(story.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(story.id) {
        if (story.kind == "image") {
            image = vm.storyPath(story.id)?.let { vm.decodeImage(it, 1600) }
        }
    }
    val ready = story.kind != "image" || image != null

    LaunchedEffect(story.id, viewersOpen, ready) {
        if (!isMine) vm.viewStory(story)
        // The auto-advance PAUSES while the viewers panel is up: a timer that kept running
        // would dismiss the viewer under the list being read.
        if (!viewersOpen && ready) {
            kotlinx.coroutines.delay(5_000)
            if (index < stories.lastIndex) index++ else onDismiss()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(
                if (story.kind == "text") storyPalette(story.palette) else Color.Black,
            ),
        ) {
            if (story.kind == "image") {
                image?.let {
                    Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
            } else {
                Text(
                    story.body.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            }

            // Tap zones over the content, under the chrome.
            Row(Modifier.fillMaxSize()) {
                Box(
                    Modifier.weight(1f).fillMaxHeight()
                        .clickable { if (index > 0) index-- },
                )
                Box(
                    Modifier.weight(2f).fillMaxHeight()
                        .clickable { if (index < stories.lastIndex) index++ else onDismiss() },
                )
            }

            Column(Modifier.fillMaxWidth().padding(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    stories.forEachIndexed { i, _ ->
                        Box(
                            Modifier.weight(1f).height(3.dp).clip(CircleShape)
                                .background(if (i <= index) Color.White else Color.White.copy(alpha = 0.35f)),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = Color.White, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    if (isMine) {
                        TextButton(onClick = { viewersOpen = true }) {
                            Text(
                                stringResource(Res.string.story_viewers_count, story.viewCount ?: 0),
                                color = Color.White,
                            )
                        }
                        TextButton(onClick = {
                            vm.deleteStory(story.id)
                            onDismiss()
                        }) {
                            Text(stringResource(Res.string.delete), color = Color.White)
                        }
                        TextButton(onClick = onCompose) {
                            Text("+", color = Color.White)
                        }
                    }
                }
            }

            if (viewersOpen) StoryViewersPanel(vm, story.id) { viewersOpen = false }

            // The image story's caption, over the bottom edge.
            if (story.kind == "image" && !story.body.isNullOrBlank() && !viewersOpen) {
                Text(
                    story.body.orEmpty(),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/**
 * Who has seen one of my stories, as a panel over the viewer.
 *
 * It is drawn inside the dialog's own window, which is why this is a `BoxScope` extension
 * rather than a `ModalBottomSheet`: a sheet opens behind a full-screen `Dialog` and reads to
 * the user as a dead tap. And it consumes taps of its own — a plain `Column` is not a hit
 * target, so without the indication-less `clickable` a tap on the list would fall through to
 * the advance and dismiss zones underneath it.
 */
@Composable
private fun BoxScope.StoryViewersPanel(vm: ChatListViewModel, storyId: Long, onDismiss: () -> Unit) {
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {}
            .padding(20.dp),
    ) {
        var viewers by remember(storyId) { mutableStateOf<List<WireStoryViewer>?>(null) }
        LaunchedEffect(storyId) { viewers = vm.storyViewers(storyId) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(Res.string.story_viewers_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
        }
        when {
            viewers == null -> Text(
                stringResource(Res.string.story_viewers_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            viewers.orEmpty().isEmpty() -> Text(
                stringResource(Res.string.story_viewers_none),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            else -> viewers.orEmpty().forEach { viewer ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // `viewer.deleted`: the view happened, and the row stays, rendered through
                    // the tombstone rather than an empty name.
                    val name = tombstoneName(viewer.deleted, viewer.displayName ?: viewer.username.orEmpty())
                    Avatar(viewer.deleted, name, viewer.avatarUrl)
                    Spacer(Modifier.width(12.dp))
                    Text(name, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

/**
 * The story composer: a text story on the curated palette, or a photo picked through the
 * platform's own picker with an optional caption.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StoryComposeSheet(vm: ChatListViewModel, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var palette by remember { mutableStateOf(0) }
    var picked by remember { mutableStateOf<PickedMedia?>(null) }
    var caption by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<StringResource?>(null) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)) {
            Text(stringResource(Res.string.story_compose_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))

            val chosen = picked
            if (chosen == null) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = { Text(stringResource(Res.string.story_text_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    STORY_PALETTES.forEachIndexed { index, colour ->
                        Box(
                            Modifier.size(34.dp).clip(CircleShape).background(colour)
                                .border(
                                    width = if (palette == index) 3.dp else 0.dp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    shape = CircleShape,
                                )
                                .clickable { palette = index },
                        )
                    }
                }
                refusal?.let {
                    Text(
                        stringResource(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !busy, onClick = {
                        scope.launch {
                            val choice = vm.pickForStory()
                            // A story is an IMAGE surface; the shared picker also offers
                            // videos, and posting one would be a silent server 422 — refused
                            // here, with words.
                            if (choice != null && choice.mime.startsWith("video/")) {
                                refusal = Res.string.story_video_refused
                            } else {
                                refusal = null
                                picked = choice
                            }
                        }
                    }) { Text(stringResource(Res.string.story_pick_photo)) }
                    TextButton(
                        enabled = text.isNotBlank() && !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                val posted = vm.postTextStoryNow(text, palette)
                                busy = false
                                if (posted) onDismiss() else refusal = Res.string.story_post_failed
                            }
                        },
                    ) { Text(stringResource(Res.string.story_post)) }
                }
            } else {
                Text(
                    stringResource(Res.string.story_photo_ready),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = caption,
                    onValueChange = { caption = it },
                    placeholder = { Text(stringResource(Res.string.story_caption_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                refusal?.let {
                    Text(
                        stringResource(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !busy, onClick = { picked = null }) { Text(stringResource(Res.string.cancel)) }
                    TextButton(enabled = !busy, onClick = {
                        scope.launch {
                            busy = true
                            val posted = vm.postImageStoryNow(chosen, caption.takeIf { it.isNotBlank() })
                            busy = false
                            if (posted) onDismiss() else refusal = Res.string.story_post_failed
                        }
                    }) { Text(stringResource(Res.string.story_post)) }
                }
            }
        }
    }
}
