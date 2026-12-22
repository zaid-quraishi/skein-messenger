package chat.skein.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.data.UserLookup
import chat.skein.net.WireUser
import chat.skein.resources.Res
import chat.skein.resources.action_message
import chat.skein.resources.retry
import chat.skein.resources.user_preview_failed
import chat.skein.resources.user_preview_missing
import chat.skein.resources.user_preview_title
import chat.skein.resources.user_preview_unreachable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Somebody else's profile, and the one thing you may do with it. */
data class UserPreviewUi(
    /**
     * True until the lookup has answered. The screen shows the thread, never an empty profile.
     */
    val loading: Boolean = true,
    /** The profile, from the lookup — `null` while loading and when there is no such user. */
    val user: WireUser? = null,
    /**
     * The lookup answered and there is nobody by that name.
     *
     * A field of its own rather than "not loading and no user", because those are not the same
     * state as "we could not reach the server", and the copy differs: `GET /users?username=`
     * answers `404` identically for a missing account and a provisional one, and that refusal
     * is what this renders — verbatim in meaning, never inferred into something more specific.
     *
     * Set only from [chat.skein.data.UserLookup.Missing], which is the endpoint's own 404.
     */
    val missing: Boolean = false,
    /**
     * The lookup never got an answer — offline, timed out, refused, or rate-limited.
     *
     * Distinct from [missing] in exactly the way [missing]'s own note demands, and the screen
     * treats them differently for the same reason: this one is retryable and says so, because
     * the person may well be there.
     */
    val unreachable: Boolean = false,
    /** True between the Message tap and the DM opening; the button is disabled meanwhile. */
    val opening: Boolean = false,
    /**
     * The DM could not be opened. Distinct from [missing]: the person exists, the network did
     * not.
     */
    val failed: Boolean = false,
)

/**
 * The lookup and the one action.
 *
 * The handle arrives as a constructor argument rather than as a method call, so there is one
 * lookup per screen and no way to point an existing instance at a second person — the route
 * carries the handle, and a new handle is a new destination.
 */
class UserPreviewViewModel(private val container: AppContainer, private val username: String) : ViewModel() {

    private val _ui = MutableStateFlow(UserPreviewUi())
    val ui: StateFlow<UserPreviewUi> = _ui.asStateFlow()

    init {
        load()
    }

    /**
     * `UserRepository.lookup` and not `findByUsername`: this screen has to TELL the reader why
     * there is no profile, and the nullable face of that call cannot — it answers `null` for a
     * 404, a timeout, a 5xx and the endpoint's 60-per-minute 429 alike, which is how "No one by
     * that name" came to be shown about accounts that merely could not be reached.
     */
    private fun load() {
        // Set SYNCHRONOUSLY, before anything is launched, so [retry]'s guard cannot observe
        // the idle state that preceded the request it is guarding — the same reason
        // `ChatListViewModel`'s siblings set `busy` outside their launch.
        _ui.value = UserPreviewUi(loading = true)
        viewModelScope.launch {
            _ui.value = when (val outcome = container.users.lookup(username)) {
                is UserLookup.Found -> UserPreviewUi(loading = false, user = outcome.user)
                UserLookup.Missing -> UserPreviewUi(loading = false, missing = true)
                UserLookup.Unreachable -> UserPreviewUi(loading = false, unreachable = true)
            }
        }
    }

    /**
     * The retry the [UserPreviewUi.unreachable] state offers.
     *
     * Only that state offers it, and that is the distinction being drawn: a 404 is an answer
     * and asking again would give the same one, while an unreachable server is a question that
     * was never asked. Guarded on `loading` so a double tap is one request.
     */
    fun retry() {
        if (_ui.value.loading) return
        load()
    }

    /**
     * Message: find-or-create, apply, hand off.
     *
     * The response is applied locally before [onOpened] runs, so the conversation screen opens
     * onto a row this device already holds instead of onto an empty transcript waiting for a
     * delta. This is `ChatListViewModel.startConversation`'s body with one difference, and it
     * is the difference this whole change exists for: the peer comes from a lookup, so a
     * person this device has never held a row for can be messaged — which the local-only path
     * cannot do, and which is what makes a shared handle worth sharing.
     */
    fun message(onOpened: (String) -> Unit) {
        val peer = _ui.value.user ?: return
        if (_ui.value.opening) return
        _ui.value = _ui.value.copy(opening = true, failed = false)
        viewModelScope.launch {
            val me = container.session.peek()?.userId.orEmpty()
            runCatching {
                val response = container.api.createDirectConversation(peer.id)
                container.conversations.applyOne(me, response.conversation, response.users)
                response.conversation.id
            }
                .onSuccess {
                    _ui.value = _ui.value.copy(opening = false)
                    onOpened(it)
                }
                .onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    _ui.value = _ui.value.copy(opening = false, failed = true)
                }
        }
    }
}

/**
 * The preview, reached from a link, a scanned QR, or `skein://u/{handle}`.
 *
 * One screen for all three entries, which is the point: whatever route a handle arrived by,
 * the person looking at it sees the same profile and takes the same deliberate tap to start a
 * chat. Nothing here acts on arrival.
 */
@Composable
fun UserPreviewScreen(vm: UserPreviewViewModel, onBack: () -> Unit, onOpenConversation: (String) -> Unit) {
    val ui by vm.ui.collectAsState()

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ScreenHeader(stringResource(Res.string.user_preview_title), onBack)

            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    ui.loading -> SyncThread(ThreadState.Weaving, Modifier.fillMaxWidth())

                    // The lookup's own refusal, rendered as it means: nobody by that name. It
                    // is deliberately not "this user does not exist" — the endpoint answers
                    // the same 404 for a provisional account, and the client is not the oracle
                    // that tells the two apart.
                    ui.missing -> Text(
                        stringResource(Res.string.user_preview_missing),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    ui.unreachable -> {
                        Text(
                            stringResource(Res.string.user_preview_unreachable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = vm::retry) { Text(stringResource(Res.string.retry)) }
                    }

                    else -> ui.user?.let { user -> UserPreviewBody(user, ui, vm, onOpenConversation) }
                }
            }
        }
    }
}

/**
 * The profile itself and its one button, lifted out so the screen above stays a `when`.
 */
@Composable
private fun UserPreviewBody(user: WireUser, ui: UserPreviewUi, vm: UserPreviewViewModel, onOpenConversation: (String) -> Unit) {
    Avatar(user.displayName ?: user.username, user.avatarUrl)
    Text(
        user.displayName.orEmpty(),
        style = MaterialTheme.typography.titleLarge,
        textAlign = TextAlign.Center,
    )
    user.username?.let {
        Text(
            "@$it",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    // Rendered as TEXT and never as anything interpreted — the same rule the member list and
    // the profile card apply to the same field, and it matters most here, where the author is
    // by definition somebody the reader has never met.
    user.about?.takeIf { it.isNotBlank() }?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }

    Spacer(Modifier.height(8.dp))
    Button(
        onClick = { vm.message(onOpenConversation) },
        enabled = !ui.opening,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(Res.string.action_message)) }

    if (ui.failed) {
        Text(
            stringResource(Res.string.user_preview_failed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
    }
}
