package chat.skein.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.skein.AppContainer
import chat.skein.ClientLog
import chat.skein.LockState
import chat.skein.call.CallState
import chat.skein.data.AppLockChangeResult
import chat.skein.data.AppLockSlot
import chat.skein.data.AppLockVerifyResult
import chat.skein.data.AppUpdate
import chat.skein.data.ArchivedSummary
import chat.skein.data.AttachmentKind
import chat.skein.data.AttachmentRepository
import chat.skein.data.AttachmentState
import chat.skein.data.ConversationRepository
import chat.skein.data.DraftSync
import chat.skein.data.MessageRepository
import chat.skein.data.Presence
import chat.skein.data.SearchHit
import chat.skein.data.SearchIntent
import chat.skein.data.SearchRepository
import chat.skein.data.SyncKeys
import chat.skein.data.Timestamps
import chat.skein.data.TransferProgress
import chat.skein.data.UpdateState
import chat.skein.data.UserLookup
import chat.skein.data.attachmentState
import chat.skein.data.toLocal
import chat.skein.db.AllBlocks
import chat.skein.db.ChatList
import chat.skein.db.ConversationGallery
import chat.skein.db.Folder
import chat.skein.db.PinnedBar
import chat.skein.db.ScheduledStrip
import chat.skein.db.User
import chat.skein.format.ProfileLinks
import chat.skein.net.DeviceRegistration
import chat.skein.net.InvitePreview
import chat.skein.net.Outcome
import chat.skein.net.ProblemReportEntry
import chat.skein.net.SkeinApiException
import chat.skein.net.SocketState
import chat.skein.net.UploadPart
import chat.skein.net.WireDevice
import chat.skein.net.WireReceipt
import chat.skein.net.WireStory
import chat.skein.net.WireStorySnapshot
import chat.skein.net.WireStoryViewer
import chat.skein.net.WireUser
import chat.skein.platform.AppLockBiometricAvailability
import chat.skein.platform.AudioPlayback
import chat.skein.platform.Claimed
import chat.skein.platform.InsertedItem
import chat.skein.platform.MediaPlatform
import chat.skein.platform.NetworkStatus
import chat.skein.platform.PickedMedia
import chat.skein.platform.StartupPhase
import chat.skein.platform.clear
import chat.skein.resources.Res
import chat.skein.resources.app_lock_changed
import chat.skein.resources.app_lock_must_differ
import chat.skein.resources.app_lock_second_added_fingerprint
import chat.skein.resources.app_lock_wrong
import chat.skein.resources.auth_pin_locked
import chat.skein.resources.auth_pin_wrong
import chat.skein.resources.delete_account_failed
import chat.skein.resources.new_chat_unreachable
import chat.skein.resources.user_preview_missing
import chat.skein.search.SearchPicker
import chat.skein.search.SearchQuery
import chat.skein.search.snippetOf
import chat.skein.sync.TypingSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import org.jetbrains.compose.resources.StringResource
import kotlin.uuid.Uuid

// ViewModels hold ephemeral UI state only — never message state. Message state lives in
// SQLDelight, and the screen is a projection of SQLDelight.

/**
 * `Pin` sits between `Code` and `Profile`, which is exactly where the server puts it: the code
 * has verified but no credential has been minted, and the same code is still alive to be
 * resubmitted with the PIN.
 */
enum class AuthStep { Email, Code, Pin, Profile }

data class AuthUi(
    val step: AuthStep = AuthStep.Email,
    val email: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
    /**
     * The code that reached `409 pin_required`. Held so the PIN step can resubmit the same code
     * — the server deliberately did not consume it — rather than asking the user to type it
     * again or issuing a second one, which would invalidate the first and turn a second factor
     * into a second round trip.
     *
     * Ephemeral view-model state, never persisted and never a route argument: it dies with the
     * screen, exactly as a pairing code does.
     */
    val pendingCode: String = "",
    /**
     * The PIN step's own refusal, as a resource rather than a message: "that PIN is wrong" and
     * "too many attempts, wait" are the two things a person on that screen can act on, and the
     * raw envelope message would say neither in their language.
     */
    val pinError: StringResource? = null,
    /**
     * Epoch millis at which another code may be asked for; `0` means never sent one.
     *
     * A DEADLINE, not a ticking counter, and that is a testability decision as much as a
     * correctness one. A counter is a coroutine that has to be cancelled on every exit path,
     * cannot be observed without virtual time, and quietly disagrees with the wall clock the
     * moment the process is backgrounded. A deadline is a number: the screen renders the
     * remainder against [Clock] and the guard compares against the same clock, so both agree by
     * construction and a test fakes one value.
     */
    val resendAtMillis: Long = 0,
) {
    /** Seconds still to wait at [now], floored at zero. `0` means the button is live. */
    fun resendIn(now: Long): Int = ((resendAtMillis - now + 999) / 1_000).coerceAtLeast(0).toInt()
}

/**
 * One code per minute per address, which is `auth-start`'s own
 * `Limit::perMinute(1)->by('as:e:'.$email)` and not a number chosen here.
 */
private const val RESEND_COOLDOWN_MILLIS = 60_000L

class AuthViewModel(private val container: AppContainer, private val deviceName: String) : ViewModel() {
    private val _ui = MutableStateFlow(AuthUi())
    val ui: StateFlow<AuthUi> = _ui.asStateFlow()

    /**
     * The just-verified or just-completed account's own row, upserted locally the moment this
     * client learns it, rather than left for the first sync.
     */
    private suspend fun persistOwnProfile(user: WireUser) {
        val u = user.toLocal()
        container.write.write {
            container.db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, if (u.deleted) 1L else 0L)
        }
    }

    fun start(email: String) {
        val current = _ui.value
        // The same address within the cooldown is a resend wearing a different button: "Change
        // email" followed immediately by Send on an unchanged address would otherwise hit the
        // server's own per-address `Limit::perMinute(1)` (`AppServiceProvider
        // ::registerRateLimiters`) exactly as an un-cooled-down [resend] press does, and show
        // the raw `429` this whole cooldown exists to prevent. A genuinely different address is
        // a different request and always sends.
        if (email == current.email && current.resendIn(nowMillis()) > 0) {
            _ui.value = current.copy(step = AuthStep.Code, busy = false, error = null)
            return
        }
        _ui.value = _ui.value.copy(busy = true, error = null, email = email)
        viewModelScope.launch {
            runCatching { container.api.authStart(email) }
                .onSuccess {
                    _ui.value = _ui.value.copy(
                        busy = false,
                        step = AuthStep.Code,
                        // Armed on SUCCESS only: a send the server refused did not spend the
                        // minute, and locking the button after a failure would strand somebody
                        // behind a cooldown for a code that was never issued.
                        resendAtMillis = nowMillis() + RESEND_COOLDOWN_MILLIS,
                    )
                }
                .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
        }
    }

    fun nowMillis(): Long = container.platform.clock.nowMillis()

    /** Ask for another code. */
    fun resend() {
        val ui = _ui.value
        if (ui.busy || ui.email.isBlank()) return
        if (ui.resendIn(nowMillis()) > 0) return
        start(ui.email)
    }

    /** Back to the address field, from the code step. */
    fun backToEmail() {
        _ui.value = _ui.value.copy(
            step = AuthStep.Email,
            busy = false,
            error = null,
            pinError = null,
            pendingCode = "",
        )
    }

    /**
     * The code step and the PIN step are one call: the PIN step resubmits the same code with
     * `pin` filled in, so there is no second endpoint and no pending-token state machine — the
     * unconsumed code IS the pending state, and its TTL bounds it.
     */
    fun verify(code: String, pushToken: String?, pin: String? = null) {
        _ui.value = _ui.value.copy(busy = true, error = null, pinError = null)
        viewModelScope.launch {
            runCatching {
                val response = container.api.authVerify(
                    email = _ui.value.email,
                    code = code,
                    device = DeviceRegistration(name = deviceName, platform = "android", pushToken = pushToken),
                    pin = pin,
                )
                container.session.save(response.token, response.user?.id ?: "", response.device.id)
                response.user?.let { persistOwnProfile(it) }
                response
            }.onSuccess { response ->
                if (response.needsProfile || response.user == null) {
                    _ui.value = _ui.value.copy(busy = false, step = AuthStep.Profile)
                } else {
                    _ui.value = _ui.value.copy(busy = false, done = true)
                    container.routeTo(container.chatListOrGate())
                    // appScope, NOT viewModelScope: routeTo() removes the auth screen from
                    // composition, viewModelScope is cancelled with it, and boot() died
                    // mid-flight — found live as "sign in, empty chat list until the app is
                    // restarted". The boot belongs to the app, not to the screen that happened
                    // to trigger it.
                    container.appScope.launch { runCatching { container.boot() } }
                }
            }.onFailure { failure ->
                /*
                 * `409 pin_required` is not an error to show: it is the account saying it has a
                 * second factor, with the code deliberately left alive. So the step advances
                 * and the code is kept for the resubmission.
                 */
                _ui.value = when ((failure as? SkeinApiException)?.apiError?.code) {
                    "pin_required" -> _ui.value.copy(busy = false, step = AuthStep.Pin, pendingCode = code)

                    "pin_invalid" -> _ui.value.copy(
                        busy = false,
                        step = AuthStep.Pin,
                        pinError = Res.string.auth_pin_wrong,
                    )

                    "account_locked" if _ui.value.step == AuthStep.Pin -> _ui.value.copy(
                        busy = false,
                        pinError = Res.string.auth_pin_locked,
                    )

                    /*
                     * `invalid_code` while on the PIN step: the kept code this step resubmits
                     * has expired since `pin_required` first arrived.
                     */
                    "invalid_code" if _ui.value.step == AuthStep.Pin -> _ui.value.copy(
                        busy = false,
                        step = AuthStep.Code,
                        pendingCode = "",
                        pinError = null,
                        resendAtMillis = nowMillis(),
                    )

                    else -> _ui.value.copy(busy = false, error = failure.message)
                }
            }
        }
    }

    /**
     * A brand-new account's own agreement was already recorded, server-side, by the `verify`
     * that got here — `policy_accepted` runs on both branches, so there is nothing left for
     * this step to record or gate on.
     */
    fun completeProfile(username: String, displayName: String) {
        _ui.value = _ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            runCatching { container.api.authProfile(username, displayName) }
                .onSuccess { response ->
                    val current = container.session.peek()
                    if (current != null) {
                        container.session.save(current.token, response.user.id, current.deviceId)
                    }
                    persistOwnProfile(response.user)
                    _ui.value = _ui.value.copy(busy = false, done = true)
                    container.routeTo(container.chatListOrGate()) // verify()'s reason
                    // appScope for the same reason as verify() above.
                    container.appScope.launch { runCatching { container.boot() } }
                }
                .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
        }
    }
}

/**
 * Which list the chat screen is showing.
 *
 * [All] and [Unread] are not folders and are never represented as ones. A folder is a row the
 * user created, with an id, a name and a position they can change; these two are neither — they
 * are not reorderable, not renameable, not removable, and they carry no row anywhere. Modelling
 * them as pseudo-folders would put two rows in `folder` that no server ever sent and that the
 * delta's whole-table replace would delete on the next poll.
 */
sealed interface ChatTab {
    data object All : ChatTab

    data object Unread : ChatTab

    /** One folder's tab, keyed on the server id the local `folder` row carries. */
    data class InFolder(val id: String) : ChatTab

    data object Archived : ChatTab
}

private val ChatTab.archived: Boolean get() = this is ChatTab.Archived
private val ChatTab.folderId: String? get() = (this as? ChatTab.InFolder)?.id
private val ChatTab.unreadOnly: Boolean get() = this is ChatTab.Unread

/**
 * The New chat sheet's own state: a lookup in flight, and the refusal from the last one.
 *
 * [error] is a string resource rather than a rendered sentence because a ViewModel that formats
 * copy is a ViewModel that has to know the locale, and this project keeps that in the
 * composable.
 */
data class NewChatUi(val busy: Boolean = false, val error: StringResource? = null)

data class ChatListUi(
    val rows: List<ChatList> = emptyList(),
    val loaded: Boolean = false,
    val tab: ChatTab = ChatTab.All,
    val folders: List<Folder> = emptyList(),
    val archived: ArchivedSummary = ArchivedSummary(any = false, unreadChats = 0),
    /**
     * How many chats the Unread tab holds, drawn on its chip: the tab's own rows counted, so
     * it cannot disagree with it, and never a locked chat or anything under decoy.
     */
    val unreadChats: Long = 0,
    /** The instant mutes are judged against. */
    val now: Long = 0,
    /**
     * Chat lock: how many conversations are locked ON this DEVICE. The rows themselves are
     * already subtracted from [rows]; this count is what the "Locked chats" entry renders, and
     * zero hides that entry entirely.
     */
    val lockedCount: Int = 0,
    /**
     * Message requests: how many conversations are waiting to be accepted.
     *
     * The rows themselves are not in [rows] and never were — `chatList` excludes them in SQL,
     * which is [lockedCount]'s lesson applied before it could be learnt a second time: a
     * filter written in this view model covered the chat list and left search, starred and the
     * forward picker listing what it hid. Zero hides the Requests entry entirely.
     *
     * A request makes no number move anywhere until it is answered.
     */
    val requestCount: Long = 0,
    /**
     * The local profiles, by id: what names the people in a system-line preview. A map rather
     * than a lambda, so an emission that changed nothing still compares equal.
     */
    val profiles: Map<String, User> = emptyMap(),
) {
    /** Names a person in a system-line preview, as the conversation's system lines do. */
    val name: (String) -> String? get() = profileName(profiles)

    /**
     * The row's preview line, as the chat list draws it (a draft aside). A system line is
     * worded from its own body with [name], as the transcript and the web word it — never from
     * the delta's generic marker, which names nobody and would otherwise replace a named line.
     */
    fun preview(row: ChatList): String? =
        row.last_system_body?.let { systemEventText(it, name) } ?: previewText(row.last_message_preview, name)

    /** Whether [row] is muted right now: an expired mute reads unmuted. */
    fun muted(row: ChatList): Boolean = chat.skein.platform.isMuted(row.muted_until, now)
}

/**
 * What the folder-management sheet is doing, so Create can be refused before it is made.
 */
data class FolderSheetUi(val busy: Boolean = false, val online: Boolean = true, val error: String? = null)

class ChatListViewModel(private val container: AppContainer) : ViewModel() {
    private val me = container.session.peek()?.userId.orEmpty()

    /** The status strip's snapshot — none under decoy. */
    val stories: StateFlow<WireStorySnapshot?> = container.stories.snapshot
        .combine(container.decoy) { snapshot, isDecoy -> if (isDecoy) null else snapshot }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        refreshStories()
    }

    fun refreshStories() {
        viewModelScope.launch { container.stories.refresh() }
    }

    /**
     * Awaited, so the composer can hold until the post lands and say so when it does not — a
     * fire-and-forget post that failed was a status silently lost.
     */
    suspend fun postTextStoryNow(body: String, palette: Int): Boolean = container.stories.postText(body, palette)

    suspend fun pickForStory(): PickedMedia? = runCatching { container.platform.media.pickImage() }.getOrNull()

    suspend fun postImageStoryNow(picked: PickedMedia, caption: String?): Boolean = container.stories.postImage(picked, caption)

    fun viewStory(story: WireStory) {
        viewModelScope.launch { container.stories.view(story) }
    }

    suspend fun storyViewers(id: Long): List<WireStoryViewer> = container.stories.viewers(id)

    fun deleteStory(id: Long) {
        viewModelScope.launch { container.stories.delete(id) }
    }

    suspend fun storyPath(id: Long): String? = container.stories.pathFor(id)

    suspend fun decodeImage(path: String, maxEdge: Int): ImageBitmap? =
        runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    /**
     * The locked conversations themselves, for the locked surface. The same chat-list query the
     * ordinary list uses, filtered to the complement of what [ui] shows — one source, two
     * presentations, so a locked chat renders with every column (preview, unread, avatar) the
     * list already computes.
     */
    val lockedRows: StateFlow<List<ChatList>> =
        if (me.isEmpty()) {
            MutableStateFlow(emptyList())
        } else {
            /*
             * The one caller allowed to ask for locked rows, and it asks across every axis that
             * can move a row off the ordinary list: both archive states, and the requests
             * destination.
             */
            val active = container.conversations
                .chatListFlow(me, archived = false, lockedChats = ConversationRepository.LockedChats.Only)
            val archived = container.conversations
                .chatListFlow(me, archived = true, lockedChats = ConversationRepository.LockedChats.Only)
            val requests = container.conversations
                .chatListFlow(me, requests = true, lockedChats = ConversationRepository.LockedChats.Only)
            combine(active, archived, requests) { a, b, c -> (a + b + c).distinctBy { it.id } }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())
        }

    /**
     * The conversations waiting under Requests, for the Requests screen.
     *
     * [lockedRows]' construction one field up: the same `chatList` statement the ordinary list
     * runs, with the destination argument flipped — so a request renders with every column the
     * list already computes (the peer's name and picture, the preview, the stamp) rather than
     * through a second query that could disagree with it about any of them.
     */
    val requestRows: StateFlow<List<ChatList>> =
        if (me.isEmpty()) {
            MutableStateFlow(emptyList())
        } else {
            container.conversations.chatListFlow(me, requests = true)
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())
        }

    /** Whether this device can authenticate at all — the row renders disabled when not. */
    val lockAvailable: Boolean get() = container.chatLock.available

    /**
     * The departure count at which this entry's Locked chats visit was unlocked, or null.
     * Memory only, in the back-stack entry's own ViewModel: it goes with the entry when the
     * list is left by Back, and with the process, so it is never restored.
     */
    private var lockedVisitAt: Long? = null

    /**
     * The gate in front of the locked surface: every visit asks once. A visit is this
     * back-stack entry while the user has not left the app, so a chat opened from the list and
     * closed again is the same visit and asks nothing.
     */
    suspend fun authenticateForLocked(): Boolean {
        val ask = lockedAsk?.takeIf { it.isActive } ?: viewModelScope.async {
            val at = container.departures.value
            container.chatLock.authenticate().also { if (it) lockedVisitAt = at }
        }.also { lockedAsk = it }
        return ask.await()
    }

    /** The ask in flight for this entry's visit, if any. */
    private var lockedAsk: Deferred<Boolean>? = null

    /** Whether this entry's visit is unlocked and the user has not left the app since. */
    fun lockedVisitOpen(): Boolean = lockedVisitAt == container.departures.value

    /**
     * So the locked surface can end its visit when the user leaves the app (not on a trusted
     * excursion).
     */
    val departures: StateFlow<Long> = container.departures

    suspend fun previewInvite(code: String): InvitePreview? = runCatching { container.api.previewInvite(code.trim()) }.getOrNull()

    /**
     * Join, then refresh the metadata delta so the group is on the list before the caller
     * navigates to it — `leave`'s rule at the opposite door.
     */
    suspend fun joinInvite(code: String): String? = runCatching {
        val joined = container.api.joinInvite(code.trim())
        container.syncEngine.refreshConversations()
        joined.conversation?.id
    }.getOrNull()

    private var firstEmissionSeen = false

    /**
     * [chat.skein.sync.SyncEngine.policyNotice], read straight through: this screen is the one
     * place it is drawn from, so there is nothing to transform.
     */
    val policyNotice: StateFlow<Int?> = container.syncEngine.policyNotice
        .combine(container.decoy) { notice, isDecoy -> if (isDecoy) null else notice }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * The reader touched the chat list while the notice was on it: continued use, so agreement
     * to the shown version is recorded, once, in the background. Drawing the notice records
     * nothing; use after it does. [chat.skein.sync.SyncEngine.policyUsed] holds the
     * once-per-version rule, so this may be called on every touch.
     *
     * On [chat.skein.AppContainer.appScope], not [viewModelScope]: opening a conversation is
     * itself a use, and leaving the chat list must not cancel the post it started.
     */
    fun policyUsed() {
        container.syncEngine.policyUsed(container.appScope)
    }

    /**
     * The notice's close button. Closing it is use too — with TalkBack it may be the only one
     * that is not a raw touch — so it records first (a no-op if already recorded), then hides
     * the notice.
     */
    fun policyDismissed() {
        policyUsed()
        container.syncEngine.dismissPolicyNotice()
    }

    /**
     * The build last offered on this device, once it has been read (null before that, so the
     * dialog never flashes for a build already answered).
     */
    private val promptedBuild = MutableStateFlow<Long?>(null)
    private val promptedLoaded = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            promptedBuild.value = container.session.get(SyncKeys.UPDATE_PROMPTED_BUILD)?.toLongOrNull()
            promptedLoaded.value = true
        }
    }

    /**
     * The newer build to offer, or null: [AppUpdate.shouldPrompt] over the update state, the
     * build already offered, the lock and the call. Drawn by the chat list, the one screen it
     * may appear on.
     */
    val updatePrompt: StateFlow<UpdateState.Available?> = combine(
        container.updateState,
        promptedBuild,
        promptedLoaded,
        container.lockState,
        container.callController.state,
    ) { state, prompted, loaded, lock, call ->
        (state as? UpdateState.Available)?.takeIf {
            loaded && AppUpdate.shouldPrompt(it, prompted, container.platform.updates.viaPlay, lock, call != CallState.Idle)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), null)

    /**
     * Update or Not now (back and an outside tap count as Not now): either records the build,
     * so it is offered once. On [container.appScope], so leaving the chat list cannot cancel
     * the write.
     */
    fun updatePromptAnswered(offer: UpdateState.Available, update: Boolean) {
        promptedBuild.value = offer.latestBuild
        container.appScope.launch {
            runCatching { container.session.put(SyncKeys.UPDATE_PROMPTED_BUILD, offer.latestBuild.toString()) }
                .onFailure { if (it is CancellationException) throw it }
        }
        if (update) container.platform.updates.start(offer.downloadUrl)
    }

    /** What the [SyncThread] under the app bar renders: the container's one flow. */
    val threadState: StateFlow<ThreadState> = container.threadState

    init {
        container.platform.startup.beginSection(StartupPhase.CHAT_LIST_QUERY)
    }

    /**
     * The selected tab, remembered per launch and never synced.
     *
     * A `MutableStateFlow` on the ViewModel and nothing else: it survives a rotation, dies
     * with the process, and is written to no table and no preference. It is a scroll position,
     * not a preference — a fact about what the user is looking at now rather than about what
     * they want — and syncing it would put a write on every tab tap.
     */
    private val selectedTab = MutableStateFlow<ChatTab>(ChatTab.All)

    /**
     * Reads only `chatList` as a Flow from SQLDelight — never a network response, never a
     * repository cache, never a `MutableStateFlow` populated by a socket handler. The tab
     * strip changes the *arguments* and nothing else.
     */
    val ui: StateFlow<ChatListUi> =
        if (me.isEmpty()) {
            MutableStateFlow(ChatListUi(loaded = true))
        } else {
            combine(
                selectedTab.flatMapLatest { tab ->
                    container.conversations
                        .chatListFlow(me, archived = tab.archived, folderId = tab.folderId, unreadOnly = tab.unreadOnly)
                        .map { tab to it }
                },
                // Paired with the mute clock for `combine`'s five-flow limit.
                container.conversations.foldersFlow().combine(container.conversations.muteClockFlow(me)) { f, now -> f to now },
                /*
                 * Paired rather than taken as a sixth flow, because `combine` types five — the
                 * same reason `ConversationViewModel` pairs profiles with the block list. They
                 * belong together: both are counts on DESTINATION rows above the list, both
                 * are derived at read time and stored nowhere, and pairing them keeps one
                 * transform rather than two that could be given different snapshots of the
                 * same store.
                 */
                container.conversations.archivedSummaryFlow(me)
                    .combine(container.conversations.requestCountFlow(me)) { a, r -> a to r },
                container.chatLock.locked.combine(container.decoy) { locked, isDecoy -> locked to isDecoy },
                container.conversations.unreadChatsFlow(me)
                    .combine(container.conversations.profilesFlow()) { count, profiles -> count to profiles },
            ) { (tab, rows), (folders, now), (archived, requests), (locked, isDecoy), (unreadChats, profiles) ->
                if (!firstEmissionSeen) {
                    firstEmissionSeen = true
                    container.platform.startup.endSection(StartupPhase.CHAT_LIST_QUERY)
                }
                ChatListUi(
                    rows = rows,
                    loaded = true,
                    tab = tab,
                    folders = folders,
                    archived = archived,
                    lockedCount = if (isDecoy) 0 else locked.size,
                    requestCount = requests,
                    unreadChats = unreadChats,
                    now = now,
                    profiles = profiles.associateBy { it.id },
                )
            }
                .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), ChatListUi())
        }

    /** Folder management is online-only and this is what the sheet refuses on. */
    private val _folderSheet = MutableStateFlow(FolderSheetUi())

    val folderSheet: StateFlow<FolderSheetUi> = combine(
        _folderSheet,
        container.platform.networkStatus.map { it is NetworkStatus.Validated },
    ) { sheet, online -> sheet.copy(online = online) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FolderSheetUi())

    fun selectTab(tab: ChatTab) {
        selectedTab.value = tab
        chosen.value = emptySet()
    }

    private var reportedFullyDrawn = false

    fun reportFullyDrawn() {
        if (reportedFullyDrawn) return
        reportedFullyDrawn = true
        container.platform.startup.reportFullyDrawn()
    }

    /**
     * The state of the New chat sheet's one field: whether a lookup is in flight, and the
     * refusal to show if the last one failed. Separate from [ChatListUi] for [_folderSheet]'s
     * reason — it belongs to a sheet that is usually closed, and folding it into the list's
     * state would redraw every row when a handle is mistyped.
     */
    private val _newChat = MutableStateFlow(NewChatUi())
    val newChat: StateFlow<NewChatUi> = _newChat.asStateFlow()

    fun dismissNewChatError() {
        _newChat.value = _newChat.value.copy(error = null)
    }

    /**
     * Open a DM with whoever owns [username].
     *
     * This read `userQueries.byUsername` and nothing else, so it could only reach somebody this
     * device had ALREADY SYNCED — a person the reader has talked to, or who shares a group with
     * them.
     */
    fun startConversation(username: String, onOpened: (String) -> Unit) {
        if (_newChat.value.busy) return
        _newChat.value = NewChatUi(busy = true)
        viewModelScope.launch {
            val outcome = container.users.lookup(username)
            val peerId = when (outcome) {
                is UserLookup.Found -> outcome.user.id

                UserLookup.Missing -> {
                    _newChat.value = NewChatUi(error = Res.string.user_preview_missing)
                    return@launch
                }

                UserLookup.Unreachable -> {
                    _newChat.value = NewChatUi(error = Res.string.new_chat_unreachable)
                    return@launch
                }
            }
            val cid = runCatching {
                val response = container.api.createDirectConversation(peerId)
                container.conversations.applyOne(me, response.conversation, response.users)
                response.conversation.id
            }.getOrNull()
            if (cid == null) {
                _newChat.value = NewChatUi(error = Res.string.new_chat_unreachable)
            } else {
                _newChat.value = NewChatUi()
                onOpened(cid)
            }
        }
    }

    private val chosen = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The selected chats' ids: a long-press selects, a tap then toggles. Only chats on screen
     * stay selected: a chat that leaves the list meanwhile, archived or moved from another
     * device, leaves the selection, so the bar's count is what its actions reach and the bar
     * goes with the last one. The Locked screen shares this ViewModel, so its rows count.
     */
    val selection: StateFlow<Set<String>> = chosen.asStateFlow()

    init {
        // Watches the rows only while something is selected, so an idle chat list costs
        // nothing.
        viewModelScope.launch {
            chosen.map { it.isNotEmpty() }.distinctUntilChanged().collectLatest { any ->
                if (!any) return@collectLatest
                combine(ui, lockedRows) { list, locked -> list to locked }.collect { (list, locked) ->
                    if (!list.loaded) return@collect
                    val onScreen = HashSet<String>().apply {
                        list.rows.forEach { add(it.id) }
                        locked.forEach { add(it.id) }
                    }
                    chosen.update { ids -> if (ids.all { it in onScreen }) ids else ids.filterTo(LinkedHashSet()) { it in onScreen } }
                }
            }
        }
    }

    fun toggleSelect(cid: String) {
        chosen.update { if (cid in it) it - cid else it + cid }
    }

    fun clearSelection() {
        chosen.value = emptySet()
    }

    /** Pin each selected chat, or unpin each when every one of [selected] is pinned. */
    fun pinSelected(selected: List<ChatList>) {
        val pin = selected.any { it.pinned == 0L }
        eachSelected { setPinned(it, pin) }
    }

    /** Mute each for [untilMillis], or unmute each with null. */
    fun muteSelected(untilMillis: Long?) = eachSelected { setMuted(it, untilMillis) }

    fun archiveSelected(archived: Boolean) = eachSelected { setArchived(it, archived) }

    fun markSelected(read: Boolean) = eachSelected { if (read) markRead(it) else markUnread(it) }

    fun moveSelected(folderId: String?) = eachSelected { setFolder(it, folderId) }

    /** Lock or unlock one chat, authenticating inside (the conversation's own call). */
    suspend fun setLocked(cid: String, locked: Boolean): Boolean = container.chatLock.setLocked(cid, locked)

    /**
     * Lock chat or Unlock chat for the one selected chat, then the selection ends. In this
     * ViewModel's scope rather than the bar's: on Android 7 to 10 the device credential's PIN
     * screen is another app's Activity, and the Locked screen that drew the bar leaves on the
     * stop it causes, which would cancel a prompt launched from the bar's scope.
     */
    fun lockSelected(cid: String, locked: Boolean) {
        viewModelScope.launch {
            setLocked(cid, locked)
            clearSelection()
        }
    }

    /** Applies [action] to every selected chat, then ends the selection. */
    private fun eachSelected(action: (String) -> Unit) {
        val ids = chosen.value
        chosen.value = emptySet()
        ids.forEach(action)
    }

    fun setPinned(cid: String, pinned: Boolean) {
        viewModelScope.launch {
            container.conversations.setPinnedLocal(cid, me, pinned)
            runCatching { container.api.setPinned(cid, pinned) }
        }
    }

    /** Mark as unread / Mark as read: the row menu's first item. */
    fun markUnread(cid: String) {
        viewModelScope.launch { container.syncEngine.markUnread(cid) }
    }

    fun markRead(cid: String) {
        viewModelScope.launch { container.syncEngine.markRead(cid) }
    }

    fun setMuted(cid: String, mutedUntilMillis: Long?) {
        viewModelScope.launch {
            container.conversations.setMutedLocal(cid, me, mutedUntilMillis)
            runCatching { container.api.setMuted(cid, mutedUntilMillis?.let { chat.skein.data.Timestamps.formatIso(it) }) }
        }
    }

    /**
     * Archives a conversation or clears the marker — a desired end state, never a toggle.
     *
     * The wire operation carries the state the user asked for, because a replayed toggle
     * inverts a state the first attempt already changed; the caller derives that state from the
     * tab it is rendering, which is exact by construction — the Archived destination holds
     * every archived conversation and every other tab holds none of them, which is what
     * `chatList`'s two arms partition on.
     */
    fun setArchived(cid: String, archived: Boolean) {
        viewModelScope.launch { container.conversations.setArchived(cid, archived) }
    }

    /**
     * [setArchived] for a gesture that offers Undo: returns the chats whose state it changed,
     * which are the ones Undo puts back. Locked chats lists archived and unarchived chats
     * together under one Archive, so "the opposite on each" took a chat that was archived
     * before the gesture out of the archive. The writes run in the ViewModel's scope, so a
     * screen closing mid-gesture does not cut them short.
     */
    suspend fun setArchivedChanged(cids: List<String>, archived: Boolean): List<String> =
        viewModelScope.async { cids.filter { container.conversations.setArchived(it, archived) } }.await()

    /**
     * Files a conversation into a folder, or unfiles it with `null`. [setArchived]'s rules.
     */
    fun setFolder(cid: String, folderId: String?) {
        viewModelScope.launch { container.conversations.setFolder(cid, folderId) }
    }

    /**
     * Creates a folder. Online only, and refused rather than queued when it is not.
     *
     * Creating needs the server's id before anything can be filed into it, so a client-minted
     * local id would need a rename-on-ack pass rewriting the `folder_id` in every queued
     * `conv.set_folder` payload — the shape `Outbox.sq::updatePayload` already is for
     * `att.upload` — for an operation a user performs perhaps five times in the life of the
     * account. And a `folder.create` that drains three hours later creates a folder the user
     * has forgotten they wanted. So assignment, which is performed constantly, is offline-first
     * ([setFolder]); management, which is rare and deliberate, is not.
     */
    fun createFolder(name: String) = mutateFolders { container.api.createFolder(name.trim()) }

    fun renameFolder(id: String, name: String) = mutateFolders { container.api.renameFolder(id, name.trim()) }

    /** One `PATCH /folders` for the whole strip, never one request per drag. */
    fun reorderFolders(ids: List<String>) = mutateFolders { container.api.reorderFolders(ids) }

    fun deleteFolder(id: String) = mutateFolders { container.api.deleteFolder(id) }

    fun dismissFolderError() {
        _folderSheet.value = _folderSheet.value.copy(error = null)
    }

    /**
     * How many of this user's conversations name [folderId] — the delete confirmation's "N
     * conversations are filed here", counted locally.
     *
     * There is no server round trip and no "are you sure, N are filed here" endpoint: the
     * device holds every conversation it participates in, so this is a query over rows already
     * in the store. Both arms are counted because an archived conversation is filed too — it
     * is in no tab, which is exactly why a count that ignored it would understate what the
     * deletion unfiles.
     */
    suspend fun conversationsIn(folderId: String): Long = container.write.write {
        // Neither arm counts requests: a conversation the user has not accepted is in no
        // folder and cannot be filed into one, so it can never be what a folder deletion
        // unfiles.
        val active = container.db.conversationQueries.chatList(me, 0L, folderId, 0L, 0L, COUNT_LIMIT).executeAsList().size
        val archived = container.db.conversationQueries.chatList(me, 1L, folderId, 0L, 0L, COUNT_LIMIT).executeAsList().size
        (active + archived).toLong()
    }

    /**
     * The one shape all four management calls share.
     *
     * On success it runs the metadata delta, which is what makes the strip converge: the
     * delta's `folders` array is complete on every page and `applyDelta` replaces the whole
     * local table from it, so the server stays the single writer of `folder` rows and no
     * second, optimistic writer can disagree with it.
     */
    private fun mutateFolders(block: suspend () -> Unit) = viewModelScope.launch {
        if (!folderSheet.value.online) {
            _folderSheet.value = _folderSheet.value.copy(error = "Folders need a connection")
            return@launch
        }
        _folderSheet.value = _folderSheet.value.copy(busy = true, error = null)
        runCatching { block() }
            .onSuccess {
                container.syncEngine.refreshConversations()
                _folderSheet.value = _folderSheet.value.copy(busy = false, error = null)
            }
            .onFailure {
                if (it is CancellationException) throw it
                _folderSheet.value = _folderSheet.value.copy(busy = false, error = it.message ?: "Could not update folders")
            }
    }

    private companion object {
        const val STOP_TIMEOUT = 5_000L

        /**
         * Well above `folders.max = 20` folders' worth of conversations; a confirmation string
         * does not need an exact answer beyond the store's own chat-list window.
         */
        const val COUNT_LIMIT = 5_000L
    }
}

/**
 * One rendered message result: everything the row draws, derived once here rather than in the
 * composable, so the whole projection is an ordinary JVM value with no Compose in it.
 */
data class SearchResultRow(
    val key: String,
    val conversationId: String,
    val localId: String?,
    val serverId: String?,
    val seq: Long?,
    val conversationTitle: String,
    val senderName: String?,
    val timeText: String,
    val snippet: String,
    val highlights: List<IntRange> = emptyList(),
    /**
     * The composable's own localised flag — see `ConversationViewModel.state`'s identical
     * `Bubble.senderDeleted` addition for why this rides beside [senderName] rather than
     * folding into it: [senderName] keeps the English fallback text non-Composable code is
     * allowed to read, and the card renders [chat.skein.ui.tombstoneName] off this flag
     * instead, the same as every other tombstone surface.
     */
    val senderDeleted: Boolean = false,
    /**
     * The hit is in Saved Messages ([isSavedMessages]), which the card names in place of
     * [conversationTitle] — that is only the id there, with no peer to take a name from.
     */
    val conversationSaved: Boolean = false,
) {
    val heldHere: Boolean get() = localId != null
}

/** The results screen's state. */
data class SearchUi(
    val titles: List<ChatList> = emptyList(),
    val messages: List<SearchResultRow> = emptyList(),
    val pickers: List<SearchPicker> = emptyList(),
)

/**
 * Search: one raw string in, two sections out.
 *
 * The whole timing policy lives in [SearchRepository.hits] — local FTS on every keystroke, the
 * server on 300 ms of idle or an explicit submit, `flatMapLatest` cancelling an in-flight
 * request, and the merge. This class supplies the input stream, settles pickers, pages, and
 * turns hits into rows; it re-implements none of it.
 */
class SearchViewModel(private val container: AppContainer) : ViewModel() {
    private val me = container.session.peek()?.userId.orEmpty()

    private val raw = MutableStateFlow("")

    /**
     * Picker outcomes the screen has settled. The parser is pure and remembers nothing between
     * calls, so these are held here and fed back into every re-parse.
     */
    private val chosen = MutableStateFlow<Map<String, String>>(emptyMap())
    private val dismissed = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The input stream [SearchRepository.hits] collects — a `StateFlow` because that type is
     * the enforcement: `hits` collects it twice, once undelayed for the local half and once
     * through the idle wait for the server half, and a cold flow collected twice would be two
     * different input streams.
     */
    private val intents = MutableStateFlow(SearchIntent(SearchQuery()))

    private val pickers = MutableStateFlow<List<SearchPicker>>(emptyList())

    /**
     * Server pages beyond the first, accumulated by [loadMore]. Reset whenever the query
     * changes, because a cursor into one result set means nothing in another.
     */
    private val more = MutableStateFlow<List<SearchHit>>(emptyList())
    private var cursor: String? = null
    private var exhausted = false
    private var paging = false

    init {
        viewModelScope.launch {
            combine(raw, chosen, dismissed) { r, c, d -> Triple(r, c, d) }
                // `mapLatest`, so a re-parse for an abandoned keystroke is cancelled rather
                // than racing the one the user is actually waiting for.
                .mapLatest { (r, c, d) -> container.search.parse(r, c, d) }
                .collect { parsed ->
                    pickers.value = parsed.pickers
                    if (parsed.query != intents.value.query) resetPaging()
                    intents.value = SearchIntent(parsed.query)
                }
        }
    }

    val ui: StateFlow<SearchUi> =
        combine(
            container.search.hits(intents),
            more,
            raw.flatMapLatest { container.search.titleMatches(it) },
            if (me.isEmpty()) flowOf(emptyList()) else container.conversations.chatListFlow(me),
            container.conversations.profilesFlow(),
        ) { hits, extra, titles, conversations, profiles ->
            // Local rows win over paged server rows for `merge`'s reason: they carry `seq` and
            // `local_id`, so a row this device holds never renders as one it does not.
            val merged = SearchRepository.merge(hits, extra)
            val titleOf = conversations.associate { it.id to (it.display_title ?: it.id) }
            val saved = conversations.filter { isSavedMessages(it.type, it.member_count) }.mapTo(HashSet()) { it.id }
            val byId = profiles.associateBy { it.id }
            // Blank is "not held", not a name — `WireUser.toLocal` falls back display_name →
            // username → "", so a profile row can exist and still say nothing.
            val name = profileName(byId)
            // The composable's own localised flag: see the identical addition at
            // `ConversationViewModel`'s own `state` combine block.
            val senderDeleted = { id: String -> byId[id]?.deleted == 1L }
            // The terms the highlight uses are read from the CURRENT query rather than from the
            // one that produced these rows, which `hits` does not surface.
            val terms = intents.value.query.terms
            val now = container.platform.clock.nowMillis()
            SearchUi(titles = titles, messages = merged.map { hit -> hit.toRow(terms, now, titleOf, name, senderDeleted, saved) })
        }
            // Combined rather than read inside the transform above, in `ConversationUi`'s
            // shape. A picker and the query it belongs to do co-vary — both come from one pure
            // parse of the same inputs — but a screen whose only interactive element
            // re-renders because of an argument rather than because of a subscription is one
            // that goes stale the day that argument stops holding.
            .combine(pickers) { ui, outstanding -> ui.copy(pickers = outstanding) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), SearchUi())

    fun onQueryChange(text: String) {
        raw.value = text
    }

    /**
     * Explicit submit: removes the idle wait and nothing else. A submit of a query already
     * consulted collapses into that consultation rather than adding one — the collapse is
     * `consultations`' `distinctUntilChanged`, placed after the wait for exactly this.
     */
    fun submit() {
        intents.value = intents.value.copy(submit = true)
    }

    /**
     * The user settled an ambiguous `from:`/`in:`; the chosen record's id is what the
     * structured query carries from the next parse on.
     */
    fun choose(picker: SearchPicker, candidateId: String) {
        chosen.value = chosen.value + (picker.value to candidateId)
    }

    /**
     * The user dismissed the picker: the operator degrades to a bare term and the query still
     * runs. No query is ever refused for its grammar.
     */
    fun dismiss(picker: SearchPicker) {
        dismissed.value = dismissed.value + picker.value
    }

    /**
     * The next server page, keyed off the server's `next_cursor`, which is the last row's
     * message id.
     *
     * An empty page is the end — the endpoint returns no total and computes none, so the only
     * honest terminator is a short page — and [exhausted] then makes every further scroll a
     * no-op rather than a request per frame.
     */
    fun loadMore() {
        if (exhausted || paging) return
        val q = intents.value.query
        if (!q.isRunnable) return
        paging = true
        viewModelScope.launch {
            val page = container.search.remote(q, cursor)
            if (page.isEmpty()) {
                exhausted = true
            } else {
                cursor = page.last().serverId
                more.value = SearchRepository.merge(more.value, page)
            }
            paging = false
        }
    }

    private fun resetPaging() {
        cursor = null
        exhausted = false
        more.value = emptyList()
    }

    private companion object {
        const val STOP_TIMEOUT = 5_000L
    }
}

private fun SearchHit.toRow(
    terms: List<String>,
    now: Long,
    titleOf: Map<String, String>,
    name: (String) -> String?,
    senderDeleted: (String) -> Boolean = { false },
    saved: Set<String> = emptySet(),
): SearchResultRow {
    val (plain, spans) = snippetOf(body.orEmpty(), terms)
    val shown = LinkIsolates(plain)
    return SearchResultRow(
        key = key,
        conversationId = conversationId,
        localId = localId,
        serverId = serverId,
        seq = seq,
        conversationTitle = titleOf[conversationId] ?: conversationId,
        // Null is "not held", never a rendered "Someone": the row shows the conversation as
        // context regardless, and a name that arrives later re-emits `profilesFlow` and fills
        // this in place.
        senderName = senderId?.let(name),
        senderDeleted = senderId?.let(senderDeleted) == true,
        conversationSaved = conversationId in saved,
        timeText = relativeTimeText(createdAt, now),
        snippet = shown.text,
        highlights = spans.map { shown.at(it) },
    )
}

/** The Starred screen: search's results list with the query taken out. */
class StarredViewModel(private val container: AppContainer) : ViewModel() {

    /**
     * The server's answer, or empty until it has one. Never a sentinel: an empty list from a
     * failed request is indistinguishable from an empty list from a successful one *here* and
     * correctly so, because the local half is what the screen is actually rendering from.
     */
    private val remote = MutableStateFlow<List<SearchHit>>(emptyList())

    /** Whether the server has been asked and has answered — not a loading spinner. */
    private val settled = MutableStateFlow(false)

    val ui: StateFlow<StarredUi> =
        combine(
            container.starred.starredFlow(),
            remote,
            container.conversations.chatListFlow(container.session.peek()?.userId.orEmpty()),
            container.conversations.profilesFlow(),
            settled,
        ) { local, server, conversations, profiles, done ->
            val titleOf = conversations.associate { it.id to (it.display_title ?: it.id) }
            val saved = conversations.filter { isSavedMessages(it.type, it.member_count) }.mapTo(HashSet()) { it.id }
            val byId = profiles.associateBy { it.id }
            // The tombstone wins over the stored (now nulled) name for every caller of this
            // lambda — a bubble's sender, a system-message actor or target, a search or
            // starred hit — through `EventText.DELETED_ACCOUNT`, this file's own
            // non-Composable layer's word for it.
            val name = profileName(byId)
            // The composable's own localised flag: see the identical addition at
            // `ConversationViewModel`'s own `state` combine block.
            val senderDeleted = { id: String -> byId[id]?.deleted == 1L }
            val now = container.platform.clock.nowMillis()
            // `merge` puts the local row first wherever both halves produced one, because the
            // local row carries `seq` and `local_id` — the two things the jump needs — and the
            // server row carries neither.
            StarredUi(
                rows = SearchRepository.merge(local, server)
                    // No terms, so no highlights: this list was not produced by matching
                    // anything, and emphasising a word here would invent a match the user
                    // never asked for.
                    .map { hit ->
                        hit.toRow(
                            terms = emptyList(),
                            now = now,
                            titleOf = titleOf,
                            name = name,
                            senderDeleted = senderDeleted,
                            saved = saved,
                        )
                    },
                settled = done,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), StarredUi())

    /**
     * Fired once when the screen opens: the server's list, and the reconcile of the local
     * mirror in the same pass.
     */
    fun refresh() {
        viewModelScope.launch {
            remote.value = container.starred.reconcileStarred()
            settled.value = true
        }
    }

    private companion object {
        const val STOP_TIMEOUT = 5_000L
    }
}

/**
 * The Starred screen's state: the merged list, and whether the server has answered yet — see
 * [StarredViewModel.settled] for why the second exists and what it is not.
 */
data class StarredUi(val rows: List<SearchResultRow> = emptyList(), val settled: Boolean = false)

/** Who a report is about — and, when there is one, which message. */
data class ReportTarget(val userId: String, val name: String, val messageId: String? = null)

internal fun callPeerName(state: ConversationUi): String = if (state.peerDeleted) DELETED_ACCOUNT else state.title.orEmpty()

/**
 * The export's title: the same blank-`title` hazard as [callPeerName], reaching
 * `ExportText.exportHeader`'s own `"Untitled"` fallback instead of the tombstone —
 * `DELETED_ACCOUNT`, matching the sender lines the same export already writes for a deleted
 * account.
 */
internal fun exportTitle(state: ConversationUi): String? = if (state.peerDeleted) DELETED_ACCOUNT else state.title

/**
 * Saved Messages: the self conversation every account holds, a dm whose only member is its
 * owner. The server has no type or flag for it (`EnsureSavedMessages`) and tests `member_count
 * <= 1` itself; a `msg.new` stub's `0` is kept out, since its members are simply not known
 * yet. The web client names it the same way (`titleOf` in `web/src/ui/ChatList.tsx`).
 */
internal fun isSavedMessages(type: String, memberCount: Long): Boolean = type == "dm" && memberCount == 1L

data class ConversationUi(
    val bubbles: List<Bubble> = emptyList(),
    /**
     * The transcript's rows, derived from [bubbles] by [transcriptRows] in the ViewModel's
     * `state` chain, after reactions and polls are merged: runs, day breaks, the unread
     * divider, albums and jumbo emoji. Newest first, keyed by [TranscriptRow.key].
     */
    val rows: List<TranscriptRow> = emptyList(),
    /** The unread marker has been read once, so the screen may place the list. */
    val markerRead: Boolean = false,
    /**
     * Whether [bubbles] come from a window that stops short of the newest message (a jump, a
     * search, or a chat opened at its divider). Carried with the rows it describes: the screen
     * waits on it to take the list down to a send, and a flag from another flow could flip a
     * frame before the rows it speaks for.
     */
    val windowed: Boolean = false,
    val loading: Boolean = true,
    /** Who is typing here, oldest first; each expires on its own. */
    val typingUserIds: List<String> = emptyList(),
    /** [typingUserIds]' first names, for a group's "Priya is typing…" ([firstName]). */
    val typingNames: List<String> = emptyList(),
    val title: String? = null,
    val avatarUrl: String? = null,
    val peerDeleted: Boolean = false,
    /**
     * Saved Messages ([isSavedMessages]): no peer, so [title] is null and the header names it.
     */
    val savedMessages: Boolean = false,
    val isGroup: Boolean = false,
    val memberCount: Long = 0,
    /** The other party in a DM, null for a group. */
    val peerUserId: String? = null,
    val peerAbout: String? = null,
    /**
     * The peer's `@handle`, from the same local `user` row.
     *
     * It exists for the request banner and for the Report entry's label, which are the two
     * places in the product that have to name a person the reader does not know: a display
     * name is chosen by its owner and two strangers may share one, so a banner asking "shall I
     * let this person write to me" that showed only a display name would be asking about
     * somebody the user cannot identify. Null while the profile has not arrived, which every
     * reader must render without.
     */
    val peerUsername: String? = null,
    /** This device's user has blocked the peer. */
    val blocked: Boolean = false,
    /**
     * Authors and event participants this device holds no profile for. The screen turns these
     * into one batched `GET /users?ids=`; deriving them here rather than fetching here keeps
     * the flow a pure projection with no I/O inside `combine`.
     */
    val unresolvedUserIds: List<String> = emptyList(),
    /**
     * The conversation holds revisions it has not applied — `last_synced_rev < last_rev`,
     * which is the same predicate `staleCursors` selects the sync engine's work with, and
     * therefore this app's own definition of "not current".
     *
     * It exists for one consumer: a derived reply count is a lower bound while it is true,
     * because a reply this device has not seen is a reply in an unapplied revision. It is
     * deliberately not a history horizon — there is no such thing here, since first sight
     * serves a conversation from `seq = 1` and the cursor never skips.
     */
    val partiallySynced: Boolean = false,
    val draft: String? = null,
    /**
     * The conversation's own wallpaper override — a [SkeinWallpapers] id, or null for "no
     * override". Straight off `conversation.wallpaper`, the second device-local column after
     * `draft`, so it arrives on the row this screen is already collecting and costs no query of
     * its own.
     *
     * Deliberately the raw stored id rather than the resolved option: the chooser has to show
     * which cell is selected, which is a different question from what is drawn — a conversation
     * with no override drawn on the global default must not show the default's cell as chosen.
     * Resolution against the device default is [ConversationViewModel.wallpaper].
     */
    val wallpaperId: String? = null,
    /**
     * The conversation's disappearing timer, seconds, null off — the server-owned mirror,
     * verbatim from the delta.
     */
    val disappearSeconds: Long? = null,
    /**
     * The two halves of the message-request gate, from the local conversation row and therefore
     * right in the first frame — `blocked`'s rule, for its reason: a banner that appeared after
     * a request could answer, or a composer that vanished a moment after it was drawn, is worse
     * than either state.
     *
     * [request] is "somebody I have no tie to opened this and I have not answered": the
     * transcript is shown as usual with a banner over it offering Accept and Block.
     */
    val request: Boolean = false,
    val pending: Boolean = false,
) {
    val newestLocalId: String? get() = bubbles.firstOrNull()?.localId
}

/**
 * One person in the message-info sheet: who they are, and when they read it.
 *
 * [readAtText] is non-null exactly on a Read row — it is what puts the time beside the name —
 * and there is deliberately no delivered-at counterpart: the server holds only the instant a
 * participant's watermark advanced, which differs from this message's arrival by however long
 * that device was offline, so presenting it as "delivered at" would be false.
 */
data class InfoRecipient(
    val userId: String,
    val name: String?,
    val avatarUrl: String?,
    val readAtText: String? = null,
    /**
     * The tombstone: true wins over [name] and [avatarUrl] at render time, and is carried as
     * its own field rather than baked in here because this row is drawn by a `@Composable`,
     * which is where `deleted_account`'s localisation lives.
     */
    val deleted: Boolean = false,
)

/**
 * The message-info sheet: who has read this message of yours, and who merely has it, in a
 * group.
 *
 * The interesting state is [nobodyYet]. A group where the message has reached nobody is a real
 * and ordinary state — it is what every message looks like for its first second — and two
 * empty headings read as a broken screen, so the sheet says it in words instead. It is
 * distinguished from [loading] and from [failed] precisely so that a dropped connection can
 * never be presented as "nobody has this yet", which would be a false statement about the
 * user's own group rather than a missing one.
 */
data class MessageInfoUi(
    val loading: Boolean = true,
    val failed: Boolean = false,
    val read: List<InfoRecipient> = emptyList(),
    val delivered: List<InfoRecipient> = emptyList(),
) {
    val nobodyYet: Boolean get() = !loading && !failed && read.isEmpty() && delivered.isEmpty()
}

class ConversationViewModel(
    private val container: AppContainer,
    private val cid: String,
    jumpToSeq: Long? = null,
    jumpToServerId: String? = null,
    /** Where the unread divider's snapshot is read from; a test gates it. */
    private val markerSource: suspend () -> UnreadMarker? = { readUnreadMarker(container, cid) },
) : ViewModel() {
    private val me = container.session.peek()?.userId.orEmpty()

    /**
     * The main composer's text. A [TextFieldState] rather than the `TextFieldValue` it
     * replaces, because `Modifier.contentReceiver` — the keyboard's route for an inline image
     * or GIF — binds only to a state-based field: its KDoc says so, and the old field's
     * `RecordingInputConnection.commitContent` always returns `false`. It lives here rather
     * than behind `remember` in `ConversationScreen`, for the reason every other piece of this
     * screen's state already does: `remember` does not survive a configuration change, and this
     * object must.
     */
    val composer: TextFieldState = TextFieldState()

    /**
     * `MutableStateFlow<Int>` limit, `flatMapLatest` into the query, +60 when the last visible
     * index approaches it. Not AndroidX Paging 3: `PagingData` is not a list, which
     * complicates the pending/acked merge and the stable-key story in exchange for windowing a
     * bounded local table.
     */
    private val limit = MutableStateFlow(PAGE)

    /** The window's upper bound on `seq`. */
    private val ceiling = MutableStateFlow(jumpToSeq?.let { it + PAGE / 2 } ?: MessageRepository.NO_CEILING)

    /**
     * `limit` and `ceiling` as one value, because the message page and the reaction page must
     * be windowed by both and by the same pair: `reactionPage`'s subquery repeats
     * `messagePage`'s `ORDER BY` and its ceiling clause textually so that the two windows are
     * literally the same rows. Combining once here is what stops the two `flatMapLatest`
     * chains below from ever being given different pairs.
     */
    private val window = combine(limit, ceiling) { l, c -> l to c }

    /** The window's current ceiling, for `UnreadMarkerTest`. */
    internal val windowCeiling: Long get() = ceiling.value

    /**
     * [window], from the moment the unread marker has been read. The marker may seed the
     * ceiling, and the page read before it was the old newest page: the screen was told the
     * marker was read while it held those rows, placed the list on them, and the seeded window
     * then replaced every row with nothing placing it again. Held back, the first rows the
     * screen sees are the window it is meant to open on. The message page, the reactions and
     * the polls all read it, so all three are the same rows.
     */
    private val openedWindow: Flow<Pair<Long, Long>> = flow {
        markerTaken.await()
        emitAll(window)
    }

    /**
     * Whether the window stops short of the newest message (a jump, or a chat opened at its
     * first unread): its newest row then changes because the window grows, not because a
     * message came, and the screen must not follow it down.
     */
    val windowed: StateFlow<Boolean> =
        ceiling.map { it != MessageRepository.NO_CEILING }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            ceiling.value != MessageRepository.NO_CEILING,
        )

    /**
     * The row the jump is aimed at, and therefore both the scroll target and the transient
     * highlight. Seeded from the route for a message this device holds; filled in by
     * [drainToTarget] for one it does not.
     */
    private val _jumpSeq = MutableStateFlow(jumpToSeq)
    val jumpSeq: StateFlow<Long?> = _jumpSeq.asStateFlow()

    /** The route's own target, the one the list OPENS on. */
    val openingJumpSeq: Long? = jumpToSeq

    /**
     * This screen was opened by a jump to a row the device did not hold, so [jumpSeq] being
     * null means the drain has not delivered it yet — which is what the screen's one-line
     * "still catching up" note is about. A plain val: it is a property of the route.
     */
    val awaitsJump: Boolean = jumpToServerId != null

    /**
     * Who is typing, each with the stamp of the frame they STARTED with, expired one by one
     * from their latest frame.
     */
    private val typingUsers = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val _firstUnreadSeq = MutableStateFlow<Long?>(null)

    /**
     * The unread divider's snapshot for this visit; null until read, and null when nothing was
     * unread.
     */
    private val _unreadMarker = MutableStateFlow<UnreadMarker?>(null)
    val unreadMarker: StateFlow<UnreadMarker?> = _unreadMarker.asStateFlow()

    /** The last emission's rows, kept while equal. */
    private val sameRows = SameRows()

    /**
     * Completed once the marker has been read. [onRead] awaits it before it writes: both run
     * on `viewModelScope` with nothing ordering them, and a lost race would show no divider on
     * a chat just opened with 13 unread. [ConversationUi.markerRead] tells the screen it may
     * place the list.
     */
    private val markerTaken = CompletableDeferred<Unit>()

    /** Emits after the user's own successful send, so a list scrolled up goes down to it. */
    private val _scrolledToBottom = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val scrolledToBottom: SharedFlow<Unit> = _scrolledToBottom.asSharedFlow()
    private val markerKnown = MutableStateFlow(false)
    val firstUnreadSeq: StateFlow<Long?> = _firstUnreadSeq.asStateFlow()

    val state: StateFlow<ConversationUi> =
        combine(
            /*
             * The decoy guard: no route reaches a conversation from the decoy, and a real one
             * left composed under a decoy unlock is replaced before the overlay lifts — but a
             * claimed or restored deep link, or a routing regression, must still never draw a
             * real message in the "empty" app.
             */
            openedWindow.flatMapLatest { (limit, ceiling) ->
                container.messages.pageFlow(cid, limit, ceiling).map { it to (ceiling != MessageRepository.NO_CEILING) }
            }
                .combine(container.decoy) { (rows, windowed), isDecoy -> (if (isDecoy) emptyList() else rows) to windowed },
            (if (me.isEmpty()) flowOf(emptyList()) else container.conversations.peerWatermarksFlow(cid, me))
                .combine(container.decoy) { peers, isDecoy -> if (isDecoy) emptyList() else peers },
            container.conversations.byIdFlow(cid).combine(container.decoy) { row, isDecoy -> if (isDecoy) null else row },
            // Who is typing, oldest first, without the frames' own times: a refresh from the
            // same typist every 6 s changes nothing on screen and re-ran every row.
            typingUsers.map { typing -> typing.entries.sortedBy { it.value }.map { it.key } }.distinctUntilChanged(),
            /* Every profile this device holds, as a Flow. */
            container.conversations.profilesFlow().combine(container.blocks.blockedIdsFlow()) { p, b -> p to b },
        ) { (rows, windowed), peers, conversation, typing, (profiles, blockedIds) ->
            /*
             * The tick branch. A DM reads the peer's participant row; a group reads the
             * conversation's aggregate. `peerWatermarks` is `user_id != :me LIMIT 1` — exactly
             * right for a DM, and for a group it would pick an arbitrary one of up to five
             * hundred members.
             *
             * A brand-new stub is typed `dm` for the duration of one round trip; it has no
             * participants and no aggregate yet, so both arms yield null and every bubble
             * shows Tick.None. Pessimistic, and corrected by the metadata delta.
             */
            val isGroup = conversation != null && conversation.type != DM
            val ticks = if (isGroup) {
                TickWatermarks(readSeq = conversation.min_read_seq, deliveredSeq = conversation.min_delivered_seq)
            } else {
                peers.firstOrNull()?.toTickWatermarks()
            }
            val byId = profiles.associateBy { it.id }
            // Blank is "not held", not a name: `WireUser.toLocal` falls back display_name →
            // username → "", so a profile row can exist and still say nothing. Returning ""
            // would print an empty label and, worse, suppress the fetch that would fix it. The
            // tombstone wins over the stored (now nulled) name for every caller of this lambda
            // — a bubble's sender, a system-message actor or target, a search or starred hit —
            // through `EventText.DELETED_ACCOUNT`, this file's own non-Composable layer's word
            // for it.
            val name = profileName(byId)
            val senderDeleted = { id: String -> byId[id]?.deleted == 1L }
            val avatar = { id: String -> byId[id]?.avatar_url?.takeIf { id !in blockedIds } }
            val bubbles = rows.map { it.toBubble(ticks, me, isGroup, senderDeleted, avatar, name) }

            // The DM header's two fields come from the peer's PROFILE, never from the
            // conversation row: `conversations_dm_has_no_title` means a DM's title is null
            // server-side, by constraint, and always will be.
            val peerId = peers.firstOrNull()?.user_id
            val peer = peerId?.let { byId[it] }
            val peerBlocked = peerId != null && !isGroup && peerId in blockedIds
            ConversationUi(
                bubbles = bubbles,
                loading = false,
                typingUserIds = typing,
                typingNames = typing.mapNotNull { name(it)?.let(::firstName) },
                title = if (isGroup) conversation.title else peer?.display_name,
                avatarUrl = if (isGroup) {
                    conversation.avatar_url
                } else if (peerBlocked) {
                    null
                } else {
                    peer?.avatar_url
                },
                peerDeleted = !isGroup && peer?.deleted == 1L,
                savedMessages = conversation != null && isSavedMessages(conversation.type, conversation.member_count),
                isGroup = isGroup,
                memberCount = conversation?.member_count ?: 0,
                peerUserId = if (isGroup) null else peerId,
                peerAbout = if (peerBlocked) null else peer?.about,
                // NOT suppressed for a blocked peer, unlike the about line and the picture:
                // the handle is how a person is identified, and a Report or Unblock row naming
                // nobody is a row the user cannot act on.
                peerUsername = if (isGroup) null else peer?.username?.ifBlank { null },
                blocked = peerBlocked,
                unresolvedUserIds = if (isGroup) unresolvedIn(rows, byId.keys) else emptyList(),
                partiallySynced = conversation != null && conversation.last_synced_rev < conversation.last_rev,
                draft = conversation?.draft,
                wallpaperId = conversation?.wallpaper,
                disappearSeconds = conversation?.disappear_seconds,
                // `== 1L` rather than `!= 0L`, and a missing row reads false: the columns are
                // absence-tolerant all the way down, so a `msg.new` stub seen before its
                // metadata delta is not a request, which is what it almost always is.
                request = conversation?.request == 1L,
                pending = conversation?.pending == 1L,
                windowed = windowed,
            )
        }
            .combine(
                openedWindow.flatMapLatest { (limit, ceiling) -> container.messages.reactionsFlow(cid, limit, me, ceiling) },
            ) { ui, chips ->
                if (chips.isEmpty()) {
                    ui
                } else {
                    // `mine` is `MAX(r.user_id = :me)` — a SQL aggregate over a comparison,
                    // which SQLDelight types nullable because an aggregate over no rows is
                    // NULL. It cannot be null here (the GROUP BY guarantees a row), so `==
                    // true` states the reading without inventing a default for a case the
                    // query cannot produce.
                    val byMessage = chips.groupBy({ it.local_id }) { ReactionChip(it.emoji, it.c, it.mine == true) }
                    ui.copy(bubbles = ui.bubbles.map { it.copy(reactions = byMessage[it.localId].orEmpty()) })
                }
            }
            /*
             * The seventh and eighth Flows, combined on for the sixth's reasons and sharing its
             * `window` for its reason: `pollPage` and `pollVotePage` repeat `messagePage`'s
             * ORDER BY and ceiling clause textually, so the same pair means literally the same
             * rows — a jumped view whose options came from a different window would draw a
             * poll's choices against the wrong bubble.
             *
             * Two queries rather than one join, because a poll's options and its votes are
             * different cardinalities over the same message: joining them would repeat every
             * option once per voter.
             */
            .combine(
                openedWindow.flatMapLatest { (limit, ceiling) ->
                    container.messages.pollOptionsFlow(cid, limit, ceiling)
                        .combine(container.messages.pollVotesFlow(cid, limit, me, ceiling)) { options, votes ->
                            options to votes
                        }
                },
            ) { ui, (options, votes) ->
                if (options.isEmpty()) {
                    ui
                } else {
                    // `mine` is nullable for `reactionPage`'s reason, one sibling along: it is
                    // an aggregate over a comparison, and the GROUP BY guarantees the row.
                    val tallies = votes.associateBy({ it.local_id to it.option_idx }) { it.c to (it.mine == true) }
                    val byMessage = options.groupBy { it.local_id }
                    ui.copy(
                        bubbles = ui.bubbles.map { bubble ->
                            val rows = byMessage[bubble.localId] ?: return@map bubble
                            bubble.copy(
                                poll = BubblePoll(
                                    options = rows.map { row ->
                                        val tally = tallies[bubble.localId to row.option_idx]
                                        PollOption(row.option_idx, row.label, tally?.first ?: 0, tally?.second ?: false)
                                    },
                                    multi = rows.first().multi != 0L,
                                    closed = rows.first().closed != 0L,
                                ),
                            )
                        },
                    )
                }
            }
            /*
             * The transcript model, last, because albums read the merged reactions: a reaction
             * takes its photo out of an album.
             */
            .combine(_unreadMarker.combine(markerKnown) { marker, known -> marker to known }) { ui, (marker, known) ->
                val rows = transcriptRows(ui.bubbles, ui.isGroup, marker, TimeZone.currentSystemDefault())
                ui.copy(rows = sameRows.of(rows), markerRead = known)
            }
            // WhileSubscribed(5_000) so a rotation or a two-second app switch does not tear
            // down and re-issue the query.
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), ConversationUi())

    /**
     * The background this conversation is drawn on: override, else this device's default, else
     * none. See [resolvedWallpaper], which the thread screen shares so one conversation never
     * appears in two appearances.
     */
    val wallpaper: StateFlow<SkeinWallpaper?> = resolvedWallpaper(container, viewModelScope, state.map { it.wallpaperId })

    /**
     * The composer's @-autocomplete candidates: every other participant holding a username, as
     * `username to displayName`. Off the live roster Flow, so a member added mid-compose
     * appears without reopening the screen.
     *
     * The list is candidates for TEXT INSERTION and nothing more — the composer inserts
     * `@handle`, and the server is the sole authority on whether that run resolves.
     */
    val mentionables: StateFlow<List<Pair<String, String>>> =
        container.conversations.rosterFlow(cid)
            .map { roster ->
                roster.mapNotNull { row ->
                    val username = row.username ?: return@mapNotNull null
                    if (row.user_id == me || row.deleted == 1L || username.isBlank()) null else username to (row.display_name ?: username)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    /**
     * Choose or clear this conversation's background.
     *
     * Nothing leaves the device. No request is issued, no revision is allocated, no sequence
     * advances, no watermark or unread count moves and the chat list does not reorder —
     * `setWallpaper` writes one nullable column and stops. That is the whole of the
     * device-local rule, and it is why this ViewModel needs no error state for it: there is no
     * failure mode beyond the local write, which is in the same transaction runner every other
     * local write uses.
     */
    fun setWallpaper(wallpaperId: String?) {
        viewModelScope.launch { container.conversations.setWallpaper(cid, wallpaperId) }
    }

    /**
     * Profiles the visible page needs and this device does not hold.
     *
     * Covers system-event actors and targets as well as message authors: both are rendered by
     * name and both can be a departed member, who is in no roster by definition. That is
     * precisely what `GET /users?ids=` exists for — the roster endpoint cannot cover them.
     *
     * Bounded by the endpoint's 100-id cap. Truncation is safe rather than lossy: the tail is
     * requested on the next emission, because the ids that resolved leave the unresolved set
     * and the ones that did not stay in it.
     */
    private fun unresolvedIn(rows: List<chat.skein.db.MessagePage>, known: Set<String>): List<String> {
        val wanted = LinkedHashSet<String>()
        rows.forEach { row ->
            val sender = row.sender_id
            if (sender == null) {
                chat.skein.data.SystemEvent.parse(row.body)?.let { event ->
                    event.actor?.let(wanted::add)
                    wanted += event.targets
                }
            } else {
                wanted += sender
            }
        }
        wanted.removeAll(known)
        wanted.remove(me)
        return wanted.take(USER_LOOKUP_CAP)
    }

    /**
     * Ids already asked for, so a profile the server declines to return — a user sharing no
     * conversation with us, which is a permanent answer — is not re-requested on every single
     * emission of a flow that emits on every message.
     */
    private val requestedProfiles = mutableSetOf<String>()

    /**
     * Fired by the screen, not from inside [state]: a `combine` transform is a projection and
     * must not perform I/O.
     */
    fun resolveProfiles(ids: List<String>) {
        val fresh = ids.filter { requestedProfiles.add(it) }
        if (fresh.isEmpty()) return
        viewModelScope.launch {
            runCatching { container.users.resolve(fresh) }
                .onFailure {
                    if (it is CancellationException) throw it
                    // A failed REQUEST is not a permanent answer, so these ids go back in the
                    // pool: leaving them marked would make one dropped connection mean every
                    // one of those bubbles stays nameless for the life of this screen.
                    requestedProfiles -= fresh.toSet()
                }
        }
    }

    /** The peer's presence, held as view state and nothing else. */
    private val _presence = MutableStateFlow<Presence>(Presence.Unavailable)
    val presence: StateFlow<Presence> = _presence.asStateFlow()

    val threadState: StateFlow<ThreadState> = container.threadState

    /**
     * Cleared when the indicator ages past its local timeout, and replaced rather than stacked
     * on every fresh signal.
     */
    private val typingExpiry = mutableMapOf<String, Job>()

    init {
        viewModelScope.launch {
            val marker = runCatching { markerSource() }.getOrElse { if (it is CancellationException) throw it else null }
            _unreadMarker.value = marker
            _firstUnreadSeq.value = marker?.firstUnreadSeq
            // The first unread is outside the loaded window: seed the ceiling exactly as a
            // jump does, so it is in `bubbles`. A route jump already chose its own window.
            val routeJump = jumpToSeq != null || jumpToServerId != null
            if (marker != null && marker.count > PAGE / 2 && !routeJump) {
                ceiling.value = marker.firstUnreadSeq + PAGE / 2
            }
            markerTaken.complete(Unit)
            markerKnown.value = true
        }
        viewModelScope.launch {
            container.typing.signals.collect { signal: TypingSignal ->
                if (signal.conversationId == cid && signal.userId != me) applyTyping(signal)
            }
        }
        if (jumpToServerId != null) viewModelScope.launch { drainToTarget(jumpToServerId) }
    }

    /** The typing indicator's expiry, from the timestamp that was already being written. */
    private fun applyTyping(signal: TypingSignal) {
        val who = signal.userId
        typingExpiry.remove(who)?.cancel()
        if (!signal.on) {
            typingUsers.update { it - who }
            return
        }
        typingUsers.update { if (who in it) it else it + (who to signal.at) }
        typingExpiry[who] = viewModelScope.launch {
            val remaining = typingRemainingMs(signal.at, container.platform.clock.nowMillis())
            if (remaining > 0) delay(remaining)
            typingUsers.update { it - who }
            typingExpiry.remove(who)
        }
    }

    /**
     * Poll the peer's presence while this screen is resumed.
     *
     * The cadence is forced rather than chosen. `last_seen_at` cannot advance more than once
     * per device per heartbeat interval — the middleware that maintains it is throttled to
     * exactly that — so polling faster returns the same answer with more requests. It stops
     * when the screen is not resumed, because an unresumed screen nobody is looking at is the
     * definition of a wasted request, and resumes with an immediate read, since the answer may
     * have changed while away.
     */
    suspend fun pollPresence(peerUserId: String) {
        while (true) {
            // Only for a present reader: a screen under the lock overlay waits here, polling
            // nobody, until an unlocked session shows.
            container.present.first { it }
            _presence.value = runCatching { container.api.presence(peerUserId) }
                .map { Presence.fromWire(it.state, it.lastSeenAt) }
                .getOrElse { if (it is CancellationException) throw it else Presence.Unavailable }
            delay(PRESENCE_POLL_MS)
        }
    }

    /**
     * A jump to a message this device does not hold: drain the conversation through the
     * existing [chat.skein.sync.SyncEngine.syncConversation] and complete the jump when the row
     * lands.
     */
    private suspend fun drainToTarget(serverId: String) {
        drainQuietly()
        val seq = container.messages.seqOfServerId(serverId) ?: return
        _jumpSeq.value = seq
        jumpToSeq(seq)
    }

    private val _jump = MutableStateFlow<JumpRequest?>(null)
    val jump: StateFlow<JumpRequest?> = _jump.asStateFlow()

    /** The screen carried out (or gave up) the jump with [nonce]: it is used once. */
    fun onJumpHandled(nonce: Long) {
        _jump.update { if (it?.nonce == nonce) null else it }
    }

    private var jumpNonce = 0L

    /**
     * Jump IN place to [seq]: the pin bar's path, whose row carries the pinned message's `seq`.
     * The ceiling moves only when the row is outside the loaded window — `jumpSeq`'s own rule,
     * `seq + PAGE / 2` — and the nonce makes a second tap on the same target a second request.
     */
    fun jumpToSeq(seq: Long) {
        val nonce = ++jumpNonce
        if (state.value.bubbles.any { it.seq == seq }) {
            _jump.value = JumpRequest(seq, nonce)
            return
        }
        ceiling.value = seq + PAGE / 2
        viewModelScope.launch {
            withTimeoutOrNull(JUMP_WAIT_MS) { state.first { ui -> ui.bubbles.any { it.seq == seq } } }
            if (jumpNonce == nonce) _jump.value = JumpRequest(seq, nonce)
        }
    }

    /**
     * Jump IN place to the message a quote names by its server id. A row the device does not
     * hold is drained through the search path's own [drainToTarget] first; if it is still not
     * held after that, nothing moves.
     */
    fun jumpToServerId(serverId: String) {
        viewModelScope.launch {
            val seq = container.messages.seqOfServerId(serverId) ?: run {
                drainQuietly()
                container.messages.seqOfServerId(serverId)
            } ?: return@launch
            jumpToSeq(seq)
        }
    }

    /**
     * The drain [drainToTarget] and [jumpToServerId] share: sync this conversation, silently.
     */
    private suspend fun drainQuietly() {
        runCatching { container.syncEngine.syncConversation(cid) }
            .onFailure {
                if (it is CancellationException) throw it
                // Silent, for `remote`'s reason: the conversation is on screen and correct as
                // far as it goes. Logged, because a drain that ALWAYS failed would otherwise
                // be indistinguishable from one that ran and found the row already present.
                ClientLog.sink("SkeinSearch", "jump drain failed: ${it::class.simpleName}: ${it.message}")
            }
    }

    fun loadOlder() {
        limit.value = limit.value + PAGE
    }

    /**
     * The newest row of a windowed transcript is on screen: read on, the prepend and append of
     * two-way paging. The window grows by a page toward the newest message, older rows staying
     * in it, so the row on screen stays in the window and the list keeps its place. Only a
     * window that already reaches the newest message returns to ordinary mode. The ⌄ button's
     * [releaseCeiling] still goes straight to the newest.
     */
    fun loadNewer() {
        val current = ceiling.value
        if (current == MessageRepository.NO_CEILING) return
        viewModelScope.launch {
            val newest = container.messages.maxSeq(cid)
            if (ceiling.value != current) return@launch
            if (current >= newest) {
                ceiling.value = MessageRepository.NO_CEILING
            } else {
                limit.value = limit.value + PAGE
                ceiling.value = minOf(current + PAGE, newest)
            }
        }
    }

    /**
     * Scrolling down past the ceiling returns the screen to ordinary mode.
     *
     * One comparison and one assignment: there is no second paging state machine, no "jumped"
     * boolean and no exit animation. Called by the screen when the newest row of the current
     * window becomes visible, which in a jumped window is the ceiling itself and in ordinary
     * mode is the newest message — where this is already a no-op.
     */
    fun releaseCeiling() {
        if (ceiling.value != MessageRepository.NO_CEILING) ceiling.value = MessageRepository.NO_CEILING
    }

    /**
     * The composer's parent, and the quotation the composer shows for it.
     *
     * A snapshot rather than a live projection, and the one place in this feature where that
     * is right: the chip lives for the seconds between choosing Reply and pressing Send, it is
     * built by [Bubble.asQuote] — the same mapping the sent reply will render with — and
     * holding a server id here is what lets the send name the parent without a second lookup.
     * Every *rendered* quotation remains a live join, which is where an edit or a delete has
     * to be visible.
     */
    private val _replyTo = MutableStateFlow<BubbleQuote?>(null)
    val replyTo: StateFlow<BubbleQuote?> = _replyTo.asStateFlow()

    fun replyTo(bubble: Bubble) {
        if (!canSend.value || state.value.blocked) return
        _replyTo.value = bubble.asQuote()
    }

    fun clearReply() {
        _replyTo.value = null
    }

    /**
     * Set ([emoji] non-null) or clear ([emoji] null) this user's reaction.
     *
     * The toggle lives here and stops here. Tapping the emoji already mine resolves to a clear
     * at compose time, so what reaches [chat.skein.data.MessageRepository.react] — and through
     * it the outbox and the server — is a desired end state that replays identically however
     * many times it is retried. The client can do this precisely because it renders its own
     * current state from the same local row.
     */
    fun react(localId: String, emoji: String?) = viewModelScope.launch { container.messages.react(localId, emoji) }

    /**
     * Set ([starred] true) or clear it — [react]'s shape, and the toggle lives at the call
     * site and stops there.
     *
     * The menu reads the current mark off the bubble it is drawn on and passes its negation,
     * so what reaches [chat.skein.data.StarRepository.star] — and through it the outbox and
     * the server — is a desired end state that replays identically however many times it is
     * retried. The client can do this precisely because it renders its own current state from
     * the same local row.
     */
    fun star(localId: String, starred: Boolean) = viewModelScope.launch { container.starred.star(localId, starred) }

    /**
     * Send a poll — [send]'s shape with a question and its options.
     *
     * The options are trimmed and the blanks dropped HERE, so an empty trailing field in the
     * composer is not an error the user has to clear. The server validates the rest (2..12,
     * distinct, 100 chars) and is the authority; this is convenience, not the rule.
     */
    fun sendPoll(question: String, options: List<String>, multi: Boolean) = viewModelScope.launch {
        val clean = options.map { it.trim() }.filter { it.isNotEmpty() }
        if (question.isBlank() || clean.size < 2) return@launch
        val parent = _replyTo.value?.messageId
        container.messages.sendPoll(cid, question.trim(), clean, multi, parent)
        _replyTo.value = null
        ownSendLanded()
    }

    /**
     * Cast, change or retract this device's user's vote — [star]'s shape with a set in place
     * of a boolean, and the whole desired end state at the call site.
     *
     * The toggle lives here rather than in the repository: a single-choice poll REPLACES, a
     * multi-select one adds or removes, and both produce one list. The repository is handed
     * the answer and never the gesture, which is what keeps a replay from meaning something
     * different from the first attempt.
     */
    fun vote(bubble: Bubble, index: Long) = viewModelScope.launch {
        val poll = bubble.poll ?: return@launch
        if (poll.closed) return@launch

        val held = poll.options.filter { it.mine }.map { it.index }
        val next = when {
            !poll.multi -> if (held == listOf(index)) emptyList() else listOf(index)
            index in held -> held - index
            else -> held + index
        }
        container.messages.vote(bubble.localId, next.map { it.toInt() }.sorted())
    }

    /** Close one's own poll — a one-way door; the menu offers it only on [Bubble.mine]. */
    fun closePoll(localId: String) = viewModelScope.launch { container.messages.closePoll(localId) }

    /**
     * The picker's candidates: every profile this device holds, minus me. Local data only — a
     * card names someone the sender already knows of, never a directory search. Empty under
     * the decoy, like the rows on the same screen.
     */
    val contactCandidates: StateFlow<List<chat.skein.db.User>> =
        container.users.allFlow()
            .combine(container.decoy) { users, isDecoy -> if (isDecoy) emptyList() else users.filter { it.id != me } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    fun sendContact(userId: String, username: String?, displayName: String?) = viewModelScope.launch {
        val parent = _replyTo.value?.messageId
        container.messages.sendContact(cid, userId, username, displayName, parent)
        _replyTo.value = null
        ownSendLanded()
    }

    /**
     * Find the device's current position to send: permission first (the ensure-first pattern
     * every capture path uses), then the last known coarse fix. Both refusals surface as
     * [locationRefused] flipping true for the composer's one status line — a silent no-op would
     * teach the user the button is broken.
     */
    val locationRefused = MutableStateFlow(false)

    private val _locationToSend = MutableStateFlow<Pair<Double, Double>?>(null)
    val locationToSend: StateFlow<Pair<Double, Double>?> = _locationToSend.asStateFlow()

    fun sendLocation() = viewModelScope.launch {
        locationRefused.value = false
        if (!container.platform.media.ensureLocationPermission()) {
            locationRefused.value = true
            return@launch
        }
        val fix = container.platform.media.currentLocation()
        if (fix == null) {
            locationRefused.value = true
            return@launch
        }
        _locationToSend.value = fix
    }

    /** The confirm's Send: the spot it showed, and nothing else. */
    fun confirmLocation() = viewModelScope.launch {
        val fix = _locationToSend.getAndUpdate { null } ?: return@launch
        val parent = _replyTo.value?.messageId
        container.messages.sendLocation(cid, fix.first, fix.second, parent = parent)
        _replyTo.value = null
        ownSendLanded()
    }

    fun cancelLocation() {
        _locationToSend.value = null
    }

    /** The maps hand-off: the platform seam, or nothing on a device with no maps app. */
    fun openLocation(location: BubbleLocation) = viewModelScope.launch {
        container.platform.media.openLocation(location.lat, location.lng, location.label)
    }

    /** Pin or unpin — a desired end state; the label at the call site decides which. */
    fun pin(localId: String, pinned: Boolean) = viewModelScope.launch { container.messages.pin(localId, pinned) }

    /** The bar's one row, or null. Derived live; stored nowhere. */
    val pinBar: StateFlow<PinnedBar?> =
        container.messages.pinBarFlow(cid)
            .map { it.firstOrNull() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), null)

    /** The pinned local ids, for the menu's Pin/Unpin label. */
    val pinnedIds: StateFlow<Set<String>> =
        container.messages.pinnedIdsFlow(cid)
            .map { it.toSet() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptySet())

    /**
     * Whether this user may pin HERE: either side of a DM, admins in a group — the server's
     * gate mirrored so the menu never draws an affordance that can only 404.
     */
    val canPin: StateFlow<Boolean> =
        container.conversations.rosterFlow(cid)
            .combine(state) { roster, ui ->
                !ui.isGroup || roster.any { it.user_id == me && it.role == "admin" }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), false)

    /** Whether THIS conversation is locked on THIS device. */
    val locked: StateFlow<Boolean> =
        container.chatLock.locked
            .map { cid in it }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), false)

    /**
     * False on a device with no credential enrolled — the item renders disabled with a hint.
     */
    val lockAvailable: Boolean get() = container.chatLock.available

    /**
     * Lock or unlock, BOTH behind the device credential. Locking asks too, because a lock
     * placed by someone holding an unattended phone is a lock its owner cannot undo.
     *
     * Returns false when the user did not authenticate; the caller shows nothing, since a
     * dismissal is a choice rather than a failure.
     */
    suspend fun setLocked(locked: Boolean): Boolean = container.chatLock.setLocked(cid, locked)

    /**
     * Whether this user may send here: everyone, unless this is an announcement group —
     * `members_can_send` closed — in which case admins only.
     */
    val canSend: StateFlow<Boolean> =
        container.conversations.byIdFlow(cid)
            .combine(container.conversations.rosterFlow(cid)) { conversation, roster ->
                val open = (conversation?.members_can_send ?: 1L) != 0L
                open || roster.any { it.user_id == me && it.role == "admin" }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), true)

    /**
     * Whether a reply is offered at all: only where the composer is drawn, the user may post
     * here and the peer is not blocked, the composer's own predicate (`mayCompose`). The reply
     * quote is drawn only inside the composer, so a target set anywhere else would be
     * invisible. The swipe, TalkBack's Reply and the bar's Reply all read this one gate.
     */
    val mayReply: StateFlow<Boolean> = canSend.combine(state) { send, ui -> send && !ui.blocked }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), true)

    init {
        // A target held when replying stops being offered (the group turns admins-only, the
        // peer is blocked) is dropped, so it cannot come back unseen with the composer.
        // Watched only while a target is held.
        viewModelScope.launch {
            _replyTo.map { it != null }.distinctUntilChanged().collectLatest { held ->
                if (!held) return@collectLatest
                mayReply.first { !it }
                _replyTo.value = null
            }
        }
    }

    /** The picker's packs, from the local mirror — the sheet opens offline. */
    val stickerPacks = container.stickers.packsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    fun stickersIn(packId: String) = container.stickers.stickersForFlow(packId)

    /** The panel's Recent stickers and GIFs, collected only while it shows. */
    val recentStickers = container.panelRecents.stickers()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    val recentGifs = container.panelRecents.gifs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    /** A GIF from the panel: no caption, and the reply target as its parent. */
    fun sendGif(sourceLocalId: String) {
        if (!mayPickMedia()) return
        val parent = _replyTo.value?.messageId
        viewModelScope.launch {
            runCatching { container.messages.sendDerived(cid, sourceLocalId, parent) }
                .onSuccess {
                    if (it == null) return@onSuccess
                    _replyTo.value = null
                    ownSendLanded()
                }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    /** Best-effort catalog refresh behind the grid; the mirror stands on failure. */
    fun refreshStickers() {
        viewModelScope.launch { container.stickers.refresh() }
    }

    /** A tray sticker, carrying the reply the composer holds, sendGif's shape. */
    fun sendSticker(stickerId: String) {
        if (!mayPickMedia()) return
        val parent = _replyTo.value?.messageId
        viewModelScope.launch {
            runCatching { container.messages.sendSticker(cid, stickerId, parent) }
                .onSuccess {
                    if (it == null) return@onSuccess
                    _replyTo.value = null
                    ownSendLanded()
                }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    private fun mayPickMedia(): Boolean = !state.value.request && _editing.value == null && canSend.value && !state.value.blocked

    private fun ownSendLanded() {
        _unreadMarker.value = null
        limit.value = PAGE
        ceiling.value = MessageRepository.NO_CEILING
        _scrolledToBottom.tryEmit(Unit)
    }

    /** The local path for a sticker's bytes, fetched once and cached. */
    suspend fun stickerPath(stickerId: String): String? = container.stickers.pathFor(stickerId)

    /** [stickerPath]'s own thumbnail twin. */
    suspend fun stickerThumbPath(stickerId: String): String? = container.stickers.thumbPathFor(stickerId)

    /**
     * Set or clear the disappearing timer — [ChatListViewModel.setMuted]'s shape: the
     * optimistic local write, then the best-effort call, because the delta is authoritative
     * for this column and heals any divergence verbatim. The affordance is gated on [canPin] —
     * the timer is the pin's authorisation exactly, so one mirrored gate serves both and
     * cannot drift from itself.
     */
    fun setDisappearTimer(seconds: Long?) {
        viewModelScope.launch {
            container.conversations.setDisappearLocal(cid, seconds)
            runCatching { container.api.setDisappearTimer(cid, seconds) }
        }
    }

    /**
     * The open sheet's fetch, or null when it is closed — [_forwarding]'s shape and for its
     * reason: ephemeral UI state about what the user is looking at, written to no table, dying
     * with the process.
     *
     * It holds the raw receipt rows rather than the rendered ones so that names and avatars
     * can be joined on in [info] from the live profile flow — a recipient whose profile
     * arrives a moment later fills in place instead of staying a monogram for as long as the
     * sheet is open.
     */
    private data class InfoFetch(
        val messageId: String,
        val loading: Boolean,
        val failed: Boolean,
        val recipients: List<WireReceipt> = emptyList(),
    )

    private val _info = MutableStateFlow<InfoFetch?>(null)

    /**
     * The message-info sheet's state, or null when no sheet is open.
     *
     * A snapshot, fetched on open and never polled. A live-updating list of five hundred rows
     * would be a subscription to the busiest per-second fact in the system, to animate
     * something nobody is watching — and it would recreate the second source of that fact which
     * `GET /messages/{id}/receipts` is deliberately built not to be (it returns a derivation
     * against one `seq`, so there is no watermark here for anything to disagree with).
     */
    val info: StateFlow<MessageInfoUi?> =
        _info.combine(container.conversations.profilesFlow()) { fetch, profiles ->
            if (fetch == null) return@combine null
            val byId = profiles.associateBy { it.id }
            val now = container.platform.clock.nowMillis()
            val rows = fetch.recipients.map { receipt ->
                val user = byId[receipt.userId]
                InfoRecipient(
                    userId = receipt.userId,
                    // Blank is "not held", never a rendered "Someone" — `toBubble`'s rule, and
                    // here the row still identifies itself by its avatar's monogram.
                    name = user?.display_name?.ifBlank { null },
                    avatarUrl = user?.avatar_url,
                    readAtText = if (receipt.read) {
                        Timestamps.parseMillis(receipt.readAt)?.let { relativeTimeText(it, now) }
                    } else {
                        null
                    },
                    deleted = user?.deleted == 1L,
                )
            }
            MessageInfoUi(
                loading = fetch.loading,
                failed = fetch.failed,
                read = rows.filterIndexed { i, _ -> fetch.recipients[i].read },
                delivered = rows.filterIndexed { i, _ -> !fetch.recipients[i].read && fetch.recipients[i].delivered },
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), null)

    /**
     *  @param messageId the server id: this route is addressed by the message's server
     *  identity, and the menu withholds the entry until there is one.
     */
    fun openInfo(messageId: String) {
        _info.value = InfoFetch(messageId, loading = true, failed = false)
        fetchInfo(messageId)
    }

    fun closeInfo() {
        _info.value = null
    }

    /**
     * Failure is a retry, not an empty list. An empty list is a statement about the message —
     * nobody has it yet — and rendering one for a dropped connection would tell the user
     * something false about their own group.
     */
    fun retryInfo() {
        _info.value?.messageId?.let(::openInfo)
    }

    private fun fetchInfo(messageId: String) = viewModelScope.launch {
        val result = runCatching { container.api.messageReceipts(messageId) }
        // The sheet may have been dismissed, or reopened on another message, while this was in
        // the air. Writing the answer in either case would repaint a sheet that is gone or,
        // far worse, attribute one message's readers to another.
        if (_info.value?.messageId != messageId) return@launch
        result
            .onSuccess { response ->
                // One batched `GET /users?ids=` for anyone this device holds no profile for —
                // the same call the transcript already makes for unresolved authors, reused
                // whole. It fills [info]'s names in place through `profilesFlow`; nothing here
                // waits for it, because a list of monograms is still a usable list.
                resolveProfiles(response.recipients.map { it.userId })
                _info.value = InfoFetch(messageId, loading = false, failed = false, response.recipients)
            }
            .onFailure {
                if (it is CancellationException) throw it
                // "Not mine", "not a participant" and "no such message" are one
                // indistinguishable 404 by the server's construction, so there is nothing here
                // to tell apart and no branch that could later start disclosing which it was.
                _info.value = InfoFetch(messageId, loading = false, failed = true)
            }
    }

    /** The local ids chosen, before [selection] prunes them. */
    private val chosen = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The selected messages, by local id, held here so that selection survives rotation.
     * Pruned on every [state] emission ([prunedSelection]): a message another device deletes
     * leaves the selection, and a pending or system row is never in it.
     */
    val selection: StateFlow<Set<String>> = chosen
        .combine(state) { ids, ui -> prunedSelection(ids, ui.bubbles) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptySet())

    /** Adds or removes one message. A row that cannot be selected is never added. */
    fun toggleSelect(localId: String) {
        val current = prunedSelection(chosen.value, state.value.bubbles)
        chosen.value = if (localId in current) current - localId else prunedSelection(current + localId, state.value.bubbles)
    }

    /** Adds every selectable one of [localIds]: an album's members. */
    fun selectAll(localIds: Collection<String>) {
        chosen.value = prunedSelection(chosen.value + localIds, state.value.bubbles)
    }

    fun clearSelection() {
        chosen.value = emptySet()
    }

    /** The body the "Select text" sheet shows, or null: [_forwarding]'s shape and reason. */
    private val _selectText = MutableStateFlow<String?>(null)
    val selectText: StateFlow<String?> = _selectText.asStateFlow()

    fun openSelectText(body: String) {
        _selectText.value = body
    }

    fun closeSelectText() {
        _selectText.value = null
    }

    /** The platform's emoji picker, for the reaction bar's "+". */
    val emojiPicker: EmojiPickerUi get() = container.platform.emojiPicker

    /**
     * The message whose reactions sheet is open, or null: [_forwarding]'s shape and reason.
     */
    private val reactionsFor = MutableStateFlow<String?>(null)

    /**
     * The open reactions sheet: the local reaction rows joined to the local `user` table, mine
     * first, and the ids with no profile for [resolveProfiles]. Nothing new rides the wire;
     * each reaction already carries its `user_id`.
     */
    val reactionsSheet: StateFlow<ReactionsSheet?> = reactionsFor
        .flatMapLatest { localId ->
            if (localId == null) {
                flowOf(null)
            } else {
                combine(container.messages.reactionsFlow(localId), container.conversations.profilesFlow()) { rows, profiles ->
                    val byId = profiles.associateBy { it.id }
                    val name = profileName(byId)
                    val reactors = rows
                        .map { Reactor(it.user_id, name(it.user_id), byId[it.user_id]?.avatar_url, it.emoji, it.user_id == me) }
                        .sortedWith(compareByDescending<Reactor> { it.mine }.thenBy { it.name.orEmpty().lowercase() })
                    val unknown = rows.map { it.user_id }.filter { it != me && it !in byId }.take(USER_LOOKUP_CAP)
                    ReactionsSheet(localId, reactors, unknown)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), null)

    fun openReactions(localId: String) {
        reactionsFor.value = localId
    }

    fun closeReactions() {
        reactionsFor.value = null
    }

    /** My own row in the sheet: clears my reaction on that message. */
    fun removeMyReaction() {
        reactionsFor.value?.let { react(it, null) }
    }

    /**
     * The messages the picker is open for, in the order they are forwarded, or null when it is
     * closed — [_editing]'s shape, and for its reason: this is ephemeral UI state about what
     * the user is looking at, so it lives on the ViewModel, is written to no table, and dies
     * with the process.
     */
    private val _forwarding = MutableStateFlow<List<String>?>(null)
    val forwarding: StateFlow<List<String>?> = _forwarding.asStateFlow()

    /**
     * The conversations chosen so far. Bounded by
     * [MessageRepository.MAX_FORWARD_DESTINATIONS].
     */
    private val _forwardTo = MutableStateFlow<Set<String>>(emptySet())
    val forwardTo: StateFlow<Set<String>> = _forwardTo.asStateFlow()

    /**
     * The picker's list: the local `chatList` query, unfiltered.
     *
     * The device holds every conversation this account is in, so there is no query to invent,
     * no endpoint to add, no paging and no empty state that means "still loading".
     */
    val forwardConversations: StateFlow<List<ChatList>> = container.conversations
        .chatListFlow(me)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    /**
     * Opens the picker for [localIds], which the caller passes in the order to forward them.
     */
    fun beginForward(localIds: List<String>) {
        _forwardTo.value = emptySet()
        _forwarding.value = localIds.takeIf { it.isNotEmpty() }
    }

    fun cancelForward() {
        _forwarding.value = null
        _forwardTo.value = emptySet()
    }

    /**
     * Adds or removes one destination, and refuses a sixth.
     *
     * The cap is enforced here, on selection, rather than on confirm, so a user is never
     * allowed to build a selection the product will then refuse — the same rule the schedule
     * sheet follows in refusing an out-of-bounds time before anything is parked rather than
     * discovering it as a `422`. Deselection is never refused, which is why the removal branch
     * comes first.
     *
     * @return false when the selection was refused, which is what the row renders as disabled.
     */
    fun toggleForwardTarget(conversationId: String): Boolean {
        val current = _forwardTo.value
        if (conversationId in current) {
            _forwardTo.value = current - conversationId
            return true
        }
        if (current.size >= MessageRepository.MAX_FORWARD_DESTINATIONS) return false
        _forwardTo.value = current + conversationId
        return true
    }

    /**
     * Sends it: N ordinary sends, one per chosen conversation, through
     * [chat.skein.data.MessageRepository.forward].
     *
     * The sheet closes optimistically, in the frame of the tap, because there is nothing to
     * wait for: the repository's per-destination commit is the durability point and every
     * failure after it is an ordinary failed bubble in the conversation it belongs to, with
     * the retry affordance already on it. A spinner here would be waiting for a network the
     * outbox exists so the user never has to wait for.
     */
    fun confirmForward() {
        val sources = _forwarding.value ?: return
        val destinations = _forwardTo.value.toList()
        cancelForward()
        if (destinations.isEmpty()) return
        // One after another, so each destination receives them in the order they were written.
        viewModelScope.launch { sources.forEach { container.messages.forward(it, destinations) } }
    }

    /** The message being edited, or null. */
    private val _editing = MutableStateFlow<Bubble?>(null)
    val editing: StateFlow<Bubble?> = _editing.asStateFlow()

    /**
     * The edit's own field, seeded with the body when Edit is chosen. The composer shows it in
     * place of [composer], whose text, the user's draft, is never touched.
     */
    val editComposer = TextFieldState()

    fun beginEdit(bubble: Bubble) {
        editComposer.setTextAndPlaceCursorAtEnd(bubble.body.orEmpty())
        _editing.value = bubble
    }

    fun cancelEdit() {
        _editing.value = null
        composerMedia.clearNotice(InsertNoticeReason.NotInEdit)
    }

    fun applyEdit(body: String) {
        val target = _editing.value ?: return
        _editing.value = null
        composerMedia.clearNotice(InsertNoticeReason.NotInEdit)
        if (body.isNotBlank()) editMessage(target.localId, body)
    }

    /** The composer clears only after this suspend returns. */
    fun send(body: String, onFailed: () -> Unit = {}, onSent: () -> Unit) {
        val parent = _replyTo.value?.messageId
        viewModelScope.launch {
            runCatching { container.messages.send(cid, body, parent) }
                .onSuccess {
                    _replyTo.value = null
                    ownSendLanded()
                    onSent()
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    // The field gave the line up at the tap; a send that could not be written
                    // hands it back rather than losing it.
                    onFailed()
                }
        }
    }

    val scheduled: StateFlow<List<ScheduledStrip>> =
        container.messages.scheduledStripFlow(cid)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    private val _scheduleSheet = MutableStateFlow(false)
    val scheduleSheet: StateFlow<Boolean> = _scheduleSheet.asStateFlow()

    /**
     * Long-press on Send. A tap sends; a long press asks when.
     *
     * `refreshScheduled` is what populates the strip on a device that does not hold the parks —
     * a fresh install, or a second handset that was not the composing one. It is additive, so
     * it can never remove the park an offline user is waiting to have sent, and it is silent on
     * failure for `drainToTarget`'s reason: the strip renders from the local table and is
     * correct as far as this device knows.
     */
    fun openScheduleSheet() {
        _scheduleSheet.value = true
        viewModelScope.launch { runCatching { container.messages.refreshScheduled(cid) } }
    }

    fun dismissScheduleSheet() {
        _scheduleSheet.value = false
    }

    /** The sheet's own live refusal, so the picker can say no before anything is sent. */
    fun refusalFor(atMillis: Long): ScheduleRefusal? = ScheduleBounds.refusalFor(atMillis, container.platform.clock.nowMillis())

    /** `now` for the picker's own bounds, from the same clock [refusalFor] judges against. */
    fun nowMillis(): Long = container.platform.clock.nowMillis()

    /**
     * Parks [body] for [atMillis].
     *
     * The bounds are checked here, before any request, so a server `422` is unreachable from a
     * correct client rather than merely unlikely — the rule `skein.search`'s config comment
     * states, applied to `skein.scheduling`. [ScheduleBounds] holds the two numbers in one
     * place precisely so the sheet's picker and this guard cannot drift apart.
     *
     * The composer clears only after `schedule` returns — i.e. after the commit — for [send]'s
     * reason: a failed write must leave the user's text in front of them.
     */
    fun schedule(body: String, atMillis: Long, onScheduled: () -> Unit) {
        if (body.isBlank() || refusalFor(atMillis) != null) return
        val parent = _replyTo.value?.messageId
        viewModelScope.launch {
            runCatching { container.messages.schedule(cid, body, parent, atMillis) }
                .onSuccess {
                    _replyTo.value = null
                    _scheduleSheet.value = false
                    onScheduled()
                }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    /**
     * Swipe-cancel on a strip entry, through the repository's outbox-first path: a park whose
     * `msg.send` is still queued is deleted locally and nothing is sent, because it never
     * reached the server; only a park the server acknowledged enqueues a `sched.cancel`. The
     * entry disappears optimistically either way.
     *
     * The return is discarded: `false` means the row was not a parked schedule, which is a
     * gesture that changes nothing and is therefore silence rather than an error.
     */
    fun cancelScheduled(localId: String) = viewModelScope.launch { container.messages.cancelScheduled(localId) }

    fun retry(localId: String) = viewModelScope.launch { container.sender.requeue(localId) }

    /**
     * Unacknowledged → removed locally with no server call; acknowledged → a queued
     * `msg.delete` against the assigned message id.
     */
    fun deleteMessage(localId: String) = viewModelScope.launch { container.messages.delete(localId) }

    fun editMessage(localId: String, body: String) = viewModelScope.launch { container.messages.edit(localId, body) }

    /**
     * The draft this screen last stored itself, so the seed can tell its own save coming back
     * from a draft that arrived from elsewhere. Written on the writer as the save commits,
     * before any echo of it can reach the screen.
     */
    @Volatile
    var ownDraft: String? = null
        private set

    fun saveDraft(text: String) = viewModelScope.launch {
        val draft = text.ifBlank { null }
        container.conversations.setDraft(cid, draft) {
            (composer.text.toString() == text).also { current -> if (current) ownDraft = draft }
        }
    }

    /**
     * The draft's other half: the same text, to the user's other devices, after
     * [DraftSync.PUT_QUIET_MS] of quiet rather than [DraftSync.SAVE_QUIET_MS].
     */
    fun pushDraft() = viewModelScope.launch {
        val push = container.conversations.draftToPush(cid) ?: return@launch
        runCatching { container.api.setDraft(cid, push.draft, Timestamps.formatIso(push.updatedAt)) }
            // An empty draft tells the server to hold NONE, so the bit it teaches us is false.
            .onSuccess { stored ->
                if (stored) container.conversations.markDraftSynced(cid, push.draft != null, push.updatedAt)
            }
            .onFailure { if (it is CancellationException) throw it }
    }

    /**
     * The composer's focus, forwarded to the repository because [DraftSync.decide] needs it
     * and the delta that consults it runs nowhere near this screen. See `composerFocus` there
     * for why both edges name the conversation.
     */
    fun composerFocus(focused: Boolean) = container.conversations.composerFocus(cid, focused)

    /**
     * The app-presence half of the read gate — see the conversation screen's effect.
     * `present`, not `foregrounded`: opening the app to the lock screen brings it to the
     * foreground, and nobody has read anything yet.
     */
    val appPresent: StateFlow<Boolean> = container.present.stateIn(viewModelScope, SharingStarted.Eagerly, container.isPresent())

    /**
     * On resume and when the newest message becomes visible: write `local_read_seq`, enqueue
     * the push, and clear that conversation's notification.
     *
     * A no-op unless the reader is present: here, at the ViewModel, where a JVM test reaches
     * it, rather than only in the screen's effect.
     */
    fun onRead() {
        if (!container.isPresent()) return
        viewModelScope.launch {
            markerTaken.await()
            val newest = container.messages.maxSeq(cid)
            if (newest > 0) {
                val marked = container.write.write {
                    val q = container.db.conversationQueries
                    q.setLocalReadSeq(newest, cid)
                    q.byId(cid).executeAsOneOrNull()?.marked_unread == 1L
                }
                if (marked) {
                    container.conversations.setMarked(cid, marked = false, readTo = newest)
                } else {
                    container.syncEngine.pushReadWatermark(cid)
                }
            }
            container.notifier.clear(cid)
        }
    }

    fun placeCall(video: Boolean = false) {
        composerMedia.onInterrupted()
        container.callController.place(cid, callPeerName(state.value), video)
    }

    /**
     * `typing = true` only from a present reader: a draft-seeded composer under the lock
     * overlay would otherwise keep telling the peer somebody is typing. `false` is always
     * allowed — it only ever withdraws a signal.
     */
    fun onTyping(on: Boolean) {
        if (on && !container.isPresent()) return
        viewModelScope.launch { runCatching { container.api.typing(cid, on) } }
    }

    fun setBlocked(userId: String, blocked: Boolean) {
        viewModelScope.launch {
            runCatching {
                if (blocked) container.blocks.block(userId, container.platform.clock.nowMillis()) else container.blocks.unblock(userId)
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    /** Accept the request, from the banner's Accept button. */
    fun acceptRequest() {
        viewModelScope.launch {
            runCatching {
                container.api.acceptConversation(cid)
                container.syncEngine.refreshConversations()
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    /**
     * File a report about [userId], optionally pointing at [messageId].
     *
     * Returns the report id, or null when the server refused — which the sheet renders as one
     * line rather than retrying: a report is filed once, deliberately, by a person, and the
     * server rate-limits it at ten an hour.
     */
    suspend fun report(userId: String, reason: String, note: String?, messageId: String? = null): Long? =
        runCatching { container.api.report(userId, reason, cid, messageId, note) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    /**
     * Which report sheet is open, or null for none — [_forwarding]'s shape and for its reason:
     * ephemeral UI state about what the user is looking at, on the ViewModel, written to no
     * table, dead with the process.
     */
    private val _reporting = MutableStateFlow<ReportTarget?>(null)
    val reporting: StateFlow<ReportTarget?> = _reporting.asStateFlow()

    fun openReport(target: ReportTarget) {
        _reporting.value = target
    }

    fun closeReport() {
        _reporting.value = null
    }

    /**
     * "Custom notification tone" for this conversation.
     *
     * Mints the conversation's channel only here, on this explicit gesture — never on first
     * message, never on first notification, never on opening the screen, and never for
     * conversations generally: a user with two hundred chats and two hundred channels has a
     * system settings screen they cannot use, and that screen is the entire UI this feature
     * hands them.
     */
    fun customiseNotifications() {
        viewModelScope.launch {
            val type = container.conversations.byId(cid)?.type ?: return@launch
            container.notifier.openConversationChannelSettings(cid, type)
        }
    }

    /** Upload progress, collected by the screen and not folded into [state]. */
    val progress: StateFlow<Map<String, TransferProgress>> = container.mediaProgress.flow

    /**
     * The one voice note playing on this device. One player, not one per row — see
     * [chat.skein.platform.AudioPlayer].
     */
    val playback: StateFlow<AudioPlayback?> = container.platform.media.player.playback

    /**
     * The media half of this screen: one [ComposerMedia] controller, shared in shape with the
     * thread's.
     */
    val composerMedia = ComposerMedia(
        container = container,
        scope = viewModelScope,
        cid = cid,
        parent = { _replyTo.value?.messageId },
        isRequest = { state.value.request },
        isEditing = { _editing.value != null },
        // The screen swaps the composer out for these; this is the backstop.
        mayCompose = { canSend.value && !state.value.blocked },
        onSent = {
            _replyTo.value = null
            ownSendLanded()
        },
    )

    init {
        viewModelScope.launch {
            composerMedia.media.collectLatest { now ->
                if (!now.holdsVoice()) return@collectLatest
                mayReply.first { !it }
                composerMedia.sendingClosed()
            }
        }
    }

    val media: StateFlow<MediaCompose> get() = composerMedia.media

    val originalQuality: StateFlow<Boolean> get() = composerMedia.originalQuality

    fun setOriginalQuality(on: Boolean) = composerMedia.setOriginalQuality(on)

    fun attachVisual() = composerMedia.attachVisual()

    fun attachDocument() = composerMedia.attachDocument()

    fun capturePhoto() = composerMedia.capturePhoto()

    fun attachVisuals() = composerMedia.attachVisuals()

    fun captureVideo() = composerMedia.captureVideo()

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    fun claimInsert(content: androidx.compose.foundation.content.TransferableContent): Claimed = composerMedia.claimInsert(content)

    fun onInserted(item: InsertedItem) = composerMedia.onInserted(item)

    fun startRecording() = composerMedia.startRecording()

    fun stopRecording() = composerMedia.stopRecording()

    fun stopRecordingAndSend() = composerMedia.stopRecordingAndSend()

    fun cancelRecording() = composerMedia.cancelRecording()

    /** The voice gesture's clock: milliseconds since boot, never the wall clock. */
    fun monotonicNow(): Long = composerMedia.monotonicNow()

    fun discardDraft() = composerMedia.discardDraft()

    fun dismissMediaNotice() = composerMedia.dismissMediaNotice()

    fun sendDraft() = composerMedia.sendDraft()

    /**
     * The lazy thumbnail fetch.
     *
     * Fired by a bubble as it comes on screen, never by the page query: the layout and the
     * BlurHash fill come from the sync batch alone, and this is what puts a picture inside the
     * box afterwards.
     */
    fun ensureThumbnail(localId: String) {
        if (!requestedThumbs.add(localId)) return
        viewModelScope.launch {
            runCatching { container.attachments.downloadThumb(localId) }.onFailure {
                if (it is CancellationException) throw it
                // A failed REQUEST is not a permanent answer: leaving the id marked would mean
                // one dropped connection keeps that bubble blurred for the life of this
                // screen.
                requestedThumbs -= localId
            }
        }
    }

    private val requestedThumbs = mutableSetOf<String>()

    /**
     * The automatic fetch for an animated original of 3 MB or less.
     *
     * Returns its [Job] rather than firing and forgetting, unlike [ensureThumbnail]: the BUBBLE
     * is the only thing that knows when it has left composition, so it is the bubble's own
     * `DisposableEffect` that cancels this, not a per-id guard kept here. Calling it twice for
     * the same id — a second bubble, or a bubble and the viewer's tap — is safe and starts no
     * second download: [chat.skein.data.AttachmentRepository.fetch]'s own per-id, reference-
     * counted single flight is what serialises that, precisely so this function can be called
     * and cancelled freely with no bookkeeping of its own.
     */
    fun ensureAnimated(localId: String): Job = viewModelScope.launch {
        runCatching { container.attachments.download(localId) }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Coil could not load the local original — the row's claim about the file is now false, so
     * it is corrected.
     */
    fun localFileMissing(localId: String) {
        viewModelScope.launch { runCatching { container.attachments.clearLocalPath(localId) } }
    }

    /**
     * A local file decoded for a bubble. Null on a platform with no bitmap decoder, on a file
     * the OS reclaimed between the row and the read, and on a decode failure — all of which
     * render as the BlurHash alone, which is a picture rather than a hole.
     */
    suspend fun decodeImage(path: String, maxEdge: Int): ImageBitmap? =
        runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    fun open(bubble: Bubble, onViewImage: (String) -> Unit) {
        val attachment = bubble.attachment ?: return
        viewModelScope.launch { openAttachment(container, bubble.localId, attachment, onViewImage) }
    }

    /**
     * Hand a downloaded document to whatever else the device can open it with.
     *
     * `MediaPlatform.share` already exists and had exactly one caller, the image viewer; this
     * is the second, and the seam gains nothing.
     */
    fun share(bubble: Bubble) {
        val attachment = bubble.attachment ?: return
        val path = attachment.localPath ?: return
        viewModelScope.launch { runCatching { container.platform.media.share(path, attachment.mime) } }
    }

    /**
     * Whether an export is running, so the sheet can offer Cancel instead of a second export.
     * Not an error state: an export that failed has already deleted its partial file, and the
     * honest surface for "it did not work" is that no share sheet opened.
     */
    private val _exporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = _exporting.asStateFlow()

    private var exportJob: Job? = null

    /**
     * Export this conversation and hand the result to the share sheet.
     *
     * The fourth caller of `MediaPlatform.share`, and the seam is unchanged. The mime is the
     * export's own determination of what it wrote — `text/plain` or `application/zip` — and
     * never anything derived from the filename, which is that call site's standing rule.
     */
    fun export(includeMedia: Boolean) {
        if (exportJob?.isActive == true) return
        _exporting.value = true
        exportJob = viewModelScope.launch {
            try {
                val file = runCatching { container.exporter.export(cid, exportTitle(state.value), includeMedia) }.getOrNull()
                if (file != null) runCatching { container.platform.media.share(file.path, file.mime) }
            } finally {
                _exporting.value = false
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
    }

    override fun onCleared() {
        container.platform.media.player.stop()
        composerMedia.close()
    }

    private companion object {
        const val PAGE = 60L
        const val STOP_TIMEOUT = 5_000L
        const val DM = "dm"
        const val USER_LOOKUP_CAP = 100

        /** How long a jump waits for its moved window to hold the target. */
        const val JUMP_WAIT_MS = 5_000L

        /**
         * The presence poll interval, equal to the server's heartbeat interval (60 s).
         *
         * Not a tuning parameter: `TouchDeviceLastSeen` writes `last_seen_at` at most once per
         * device per heartbeat interval, so a faster poll returns the same value with more
         * requests. A *fresher* answer is bought by shortening the heartbeat — a battery and
         * request-volume decision with a config key already in place — and never by a second
         * constant on this side, which would give the product two answers to "is this user
         * live".
         */
        const val PRESENCE_POLL_MS = 60_000L
    }
}

internal suspend fun readUnreadMarker(container: AppContainer, cid: String): UnreadMarker? = withContext(Dispatchers.IO) {
    // Two reads on IO, as the page reads, not through the write queue: the page now waits for
    // the marker, and a chat opened while sync writes must not wait behind it.
    val first = container.db.messageQueries.firstUnreadSeq(cid).executeAsOneOrNull()?.first_unread_seq ?: return@withContext null
    val row = container.db.conversationQueries.byId(cid).executeAsOneOrNull() ?: return@withContext null
    val count = (row.last_seq - row.local_read_seq).coerceAtLeast(0)
    if (count > 0) UnreadMarker(first, count) else null
}

/** A jump in place: the target `seq`, and a nonce so the same target can jump twice. */
data class JumpRequest(val seq: Long, val nonce: Long)

/** Why a chosen instant cannot be scheduled — the two bounds, as the two things to say. */
enum class ScheduleRefusal { TooSoon, TooFar }

/**
 * `skein.scheduling`'s two protocol bounds, mirrored here once.
 *
 * They are mirrored rather than fetched because they are protocol bounds the client enforces
 * identically: with both sides holding them, a server `422` is unreachable from a correct
 * client rather than merely unlikely, which is what makes the sheet able to refuse a time
 * before any request exists.
 */
object ScheduleBounds {
    /** `skein.scheduling.min_lead_seconds = 60`. */
    const val MIN_LEAD_MS: Long = 60_000L

    /** `skein.scheduling.max_horizon_days = 365`. */
    const val MAX_HORIZON_MS: Long = 365L * 24 * 60 * 60 * 1000L

    const val MINUTE_MS: Long = 60_000L

    /** Null when [atMillis] is schedulable from [now]; otherwise which bound it broke. */
    fun refusalFor(atMillis: Long, now: Long): ScheduleRefusal? = when {
        atMillis - now < MIN_LEAD_MS -> ScheduleRefusal.TooSoon
        atMillis - now > MAX_HORIZON_MS -> ScheduleRefusal.TooFar
        else -> null
    }

    /**
     * [millis] truncated to the minute the sheet displays.
     *
     * Truncated and not rounded: rounding a chosen instant up would schedule a message for a
     * minute the user did not pick, and rounding one down after the bound was checked could
     * put it under the floor. The picker's own values are minute-granular, so this is the
     * display normalisation rather than a second policy.
     */
    fun toMinute(millis: Long): Long = millis - millis.mod(MINUTE_MS)
}

/** Whether a thread's composer is drawn, and if not, why. */
enum class ThreadGate { Open, AdminsOnly, Blocked }

data class ThreadUi(
    val bubbles: List<Bubble> = emptyList(),
    /**
     * [bubbles] grouped by the transcript's rules: runs, names, avatars and albums, oldest
     * first as the thread lists them.
     */
    val rows: List<TranscriptRow> = emptyList(),
    val isGroup: Boolean = false,
    /**
     * The conversation's wallpaper override, so a thread is drawn on the same ground its
     * conversation is. Off the `conversation` row this flow already collects — no second
     * query.
     */
    val wallpaperId: String? = null,
)

/**
 * The resolved background for one conversation — override, else this device's global default,
 * else none ([SkeinWallpapers.resolve]) — shared by the conversation screen and its threads.
 */
internal fun resolvedWallpaper(container: AppContainer, scope: CoroutineScope, overrideId: Flow<String?>): StateFlow<SkeinWallpaper?> {
    val deviceDefault = MutableStateFlow<String?>(null)
    scope.launch { deviceDefault.value = container.session.get(chat.skein.data.SyncKeys.WALLPAPER_DEFAULT) }
    return combine(overrideId.distinctUntilChanged(), deviceDefault, SkeinWallpapers::resolve)
        .stateIn(scope, SharingStarted.WhileSubscribed(WALLPAPER_STOP_TIMEOUT), null)
}

private const val WALLPAPER_STOP_TIMEOUT = 5_000L

/**
 * One root message and its direct replies.
 *
 * A filtered view, not a second conversation. It opens with no request, holds no cursor, no
 * watermark, no unread count and no notification of its own, and it writes no per-thread read
 * state — per-thread read state is per-message state wearing a different name. Reading advances
 * the ordinary watermark by the ordinary rule, which is the rule [ConversationViewModel.onRead]
 * already applies on the screen this one is opened from: a second call here would be a second
 * mechanism for one watermark, and the thread is unreachable without passing through the first.
 */
class ThreadViewModel(private val container: AppContainer, private val cid: String, rootLocalId: String) : ViewModel() {
    /** The sticker byte cache's resolver — the conversation screen's, verbatim. */
    suspend fun stickerPath(stickerId: String): String? = container.stickers.pathFor(stickerId)

    /** [ConversationViewModel.stickerThumbPath]'s own shape. */
    suspend fun stickerThumbPath(stickerId: String): String? = container.stickers.thumbPathFor(stickerId)

    private val me = container.session.peek()?.userId.orEmpty()

    /** The last emission's rows, kept while equal. */
    private val sameRows = SameRows()

    /**
     * The root's server id, which `threadPage` binds and a reply names as its parent.
     *
     * The route carries the local id (see [ThreadRoute]) and this is the point lookup that
     * turns one into the other, held as a Flow so the query starts the moment it resolves
     * rather than the screen having to wait on it. It stays null only for a root with no
     * acknowledgement — which the reply-count affordance cannot be drawn on, since a message
     * nobody can name on the wire has no replies.
     */
    private val root = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch { root.value = container.messages.byLocalId(rootLocalId)?.server_id }
    }

    fun hasRoot(): Boolean = root.value != null

    /**
     * Whether this user may compose in this thread, by the conversation screen's own two
     * gates: an announcement group (`members_can_send` closed) takes messages from admins
     * only, and a DM with a peer this device has blocked takes none. Eager, because
     * [composerMedia] reads it with nothing collecting.
     */
    val gate: StateFlow<ThreadGate> = combine(
        container.conversations.byIdFlow(cid),
        container.conversations.rosterFlow(cid),
        container.blocks.blockedIdsFlow(),
    ) { conversation, roster, blockedIds ->
        val isGroup = conversation != null && conversation.type != DM
        val open = (conversation?.members_can_send ?: 1L) != 0L || roster.any { it.user_id == me && it.role == "admin" }
        val peerBlocked = !isGroup && roster.firstOrNull { it.user_id != me }?.user_id?.let { it in blockedIds } == true
        when {
            peerBlocked -> ThreadGate.Blocked
            !open -> ThreadGate.AdminsOnly
            else -> ThreadGate.Open
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ThreadGate.Open)

    val canSend: StateFlow<Boolean> = gate.map { it == ThreadGate.Open }.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * The thread composer's text: a state-based field a keyboard can insert into, held here
     * for the main composer's reason — it survives a configuration change.
     */
    val composer = TextFieldState()

    /** The conversation row, for [composerMedia]'s live request check. */
    private val conversationRow = container.conversations.byIdFlow(cid).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _ownReply = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val ownReply: SharedFlow<String> = _ownReply.asSharedFlow()

    /**
     * The thread's media controller: a keyboard GIF picked in the thread composer is sent as a
     * reply to the root, through the conversation's own rules. A thread has no edit bar, so it
     * is never editing.
     */
    val composerMedia = ComposerMedia(
        container = container,
        scope = viewModelScope,
        cid = cid,
        parent = { root.value },
        isRequest = { conversationRow.value?.request == 1L },
        mayCompose = { canSend.value },
        send = { staged, caption, parent, albumId ->
            container.messages.sendMedia(cid, staged, caption, parent, albumId).also { _ownReply.tryEmit(it) }
        },
    )

    init {
        viewModelScope.launch {
            composerMedia.media.collectLatest { now ->
                if (!now.holdsVoice()) return@collectLatest
                canSend.first { !it }
                composerMedia.sendingClosed()
            }
        }
    }

    /** The thread's staged files go with it. */
    override fun onCleared() {
        composerMedia.close()
    }

    val state: StateFlow<ThreadUi> =
        combine(
            root.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else container.messages.threadFlow(cid, id) },
            if (me.isEmpty()) flowOf(emptyList()) else container.conversations.peerWatermarksFlow(cid, me),
            container.conversations.byIdFlow(cid),
            container.conversations.profilesFlow(),
            container.blocks.blockedIdsFlow(),
        ) { rows, peers, conversation, profiles, blockedIds ->
            // The same two-source tick branch the main flow takes, for the same reason: these
            // are the same messages, and a reply that reads "delivered" in the transcript and
            // "sent" in its thread would be one message with two states.
            val isGroup = conversation != null && conversation.type != DM
            val ticks = if (isGroup) {
                TickWatermarks(readSeq = conversation.min_read_seq, deliveredSeq = conversation.min_delivered_seq)
            } else {
                peers.firstOrNull()?.toTickWatermarks()
            }
            val byId = profiles.associateBy { it.id }
            // The tombstone wins over the stored (now nulled) name for every caller of this
            // lambda — a bubble's sender, a system-message actor or target, a search or
            // starred hit — through `EventText.DELETED_ACCOUNT`, this file's own
            // non-Composable layer's word for it.
            val name = profileName(byId)
            // The composable's own localised flag: see the identical addition at
            // `ConversationViewModel`'s own `state` combine block.
            val senderDeleted = { id: String -> byId[id]?.deleted == 1L }
            // The run's avatar, the chat's own: a blocked author's picture withheld.
            val avatar = { id: String -> byId[id]?.avatar_url?.takeIf { id !in blockedIds } }
            val bubbles = rows.map { it.toBubble(ticks, me, isGroup, senderDeleted, avatar, name) }
            ThreadUi(
                bubbles = bubbles,
                // transcriptRows takes and gives newest first; the thread lists oldest first.
                rows = sameRows.of(
                    transcriptRows(bubbles.asReversed(), isGroup, marker = null, TimeZone.currentSystemDefault()).asReversed(),
                ),
                isGroup = isGroup,
                wallpaperId = conversation?.wallpaper,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(THREAD_STOP_TIMEOUT), ThreadUi())

    /**
     * The same ground the conversation screen paints, resolved by the same function — a reply
     * read in its thread and in the transcript is one message on one background.
     */
    val wallpaper: StateFlow<SkeinWallpaper?> = resolvedWallpaper(container, viewModelScope, state.map { it.wallpaperId })

    fun send(body: String, onSent: () -> Unit) {
        val parent = root.value ?: return
        if (!canSend.value) return
        viewModelScope.launch {
            runCatching { container.messages.send(cid, body, parent) }
                .onSuccess { id ->
                    _ownReply.tryEmit(id)
                    onSent()
                }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun react(localId: String, emoji: String?) = viewModelScope.launch { container.messages.react(localId, emoji) }

    fun retry(localId: String) = viewModelScope.launch { container.sender.requeue(localId) }

    fun deleteMessage(localId: String) = viewModelScope.launch { container.messages.delete(localId) }

    /** The platform's emoji picker, for the reaction bar's "+". */
    val emojiPicker: EmojiPickerUi get() = container.platform.emojiPicker

    /**
     * The conversation's selection, on the same rules: the thread's long-press selects too,
     * since the menu it opened is gone.
     */
    private val chosen = MutableStateFlow<Set<String>>(emptySet())

    val selection: StateFlow<Set<String>> = chosen
        .combine(state) { ids, ui -> prunedSelection(ids, ui.bubbles) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(THREAD_STOP_TIMEOUT), emptySet())

    fun toggleSelect(localId: String) {
        val current = prunedSelection(chosen.value, state.value.bubbles)
        chosen.value = if (localId in current) current - localId else prunedSelection(current + localId, state.value.bubbles)
    }

    /** Adds every selectable one of [localIds]: an album's members, as in the conversation. */
    fun selectAll(localIds: Collection<String>) {
        chosen.value = prunedSelection(chosen.value + localIds, state.value.bubbles)
    }

    fun clearSelection() {
        chosen.value = emptySet()
    }

    /**
     * A media reply renders here too, so it needs the same lazy thumbnail fetch and the same
     * decoder the main flow uses — the picture is in the batch's `blurhash` either way, and
     * this is what puts the thumbnail inside the box afterwards.
     */
    fun ensureThumbnail(localId: String) {
        if (!requestedThumbs.add(localId)) return
        viewModelScope.launch {
            runCatching { container.attachments.downloadThumb(localId) }.onFailure {
                if (it is CancellationException) throw it
                requestedThumbs -= localId
            }
        }
    }

    private val requestedThumbs = mutableSetOf<String>()

    /**
     * [ConversationViewModel.ensureAnimated]'s own shape, for the same reply-bubble reason
     * [ensureThumbnail] above gives.
     */
    fun ensureAnimated(localId: String): Job = viewModelScope.launch {
        runCatching { container.attachments.download(localId) }.onFailure { if (it is CancellationException) throw it }
    }

    /** [ConversationViewModel.localFileMissing]'s own shape. */
    fun localFileMissing(localId: String) {
        viewModelScope.launch { runCatching { container.attachments.clearLocalPath(localId) } }
    }

    suspend fun decodeImage(path: String, maxEdge: Int): ImageBitmap? =
        runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    private companion object {
        const val THREAD_STOP_TIMEOUT = 5_000L
        const val DM = "dm"
    }
}

/** Opening one attachment, wherever it was tapped. */
internal suspend fun openAttachment(
    container: AppContainer,
    localId: String,
    attachment: BubbleAttachment,
    onViewImage: (String) -> Unit,
) {
    if (attachment.state == AttachmentState.EVICTED) return
    // The viewer opens immediately and shows the thumbnail while the original arrives; every
    // other kind needs the bytes in hand before it can hand them on.
    if (attachment.kind == chat.skein.data.AttachmentKind.IMAGE) {
        onViewImage(localId)
        return
    }
    val path = attachment.localPath ?: run {
        if (runCatching { container.attachments.download(localId) }.getOrNull() != AttachmentState.HELD) return
        container.attachments.byLocalId(localId)?.local_path ?: return
    }
    if (attachment.kind == chat.skein.data.AttachmentKind.VOICE) {
        container.platform.media.player.toggle(path)
    } else {
        container.platform.media.openExternally(path, attachment.mime)
    }
}

/**
 * @param path what to decode: the original once it is held, the thumbnail until then, null
 *  while neither is on disk.
 */
data class MediaViewerUi(val path: String? = null, val mime: String = "", val original: Boolean = false, val animated: Boolean = false)

/** The minimal viewer: the decoded original, a dismiss, a share. */
class MediaViewerViewModel(private val container: AppContainer, private val localId: String) : ViewModel() {

    val ui: StateFlow<MediaViewerUi> = container.attachments.byLocalIdFlow(localId)
        .map { row ->
            when {
                row == null -> MediaViewerUi()
                row.local_path != null -> MediaViewerUi(row.local_path, row.mime, original = true, animated = row.animated == 1L)
                else -> MediaViewerUi(row.thumb_path, row.mime, original = false, animated = row.animated == 1L)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(VIEWER_STOP_TIMEOUT), MediaViewerUi())

    init {
        // One fetch of the original per open. A `410` here is the same correction it is
        // everywhere else: the row is recorded evicted, the thumbnail stays on screen, and
        // nothing is reported as a failure.
        viewModelScope.launch { runCatching { container.attachments.download(localId) } }
    }

    fun share() {
        val current = ui.value
        val path = current.path ?: return
        viewModelScope.launch { runCatching { container.platform.media.share(path, current.mime) } }
    }

    suspend fun decode(path: String, maxEdge: Int): ImageBitmap? = runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    private companion object {
        const val VIEWER_STOP_TIMEOUT = 5_000L
    }
}

/**
 * The three groupings the grid filters by — the three the renderers already distinguish, and
 * not one per `kind`.
 *
 * Images and video share a tab because they share a cell: both lay out from `width`/`height`,
 * both paint a BlurHash, both show a thumbnail the attachment store fetched, and a user
 * looking for "that picture" does not first decide whether it moved. Documents and voice are
 * their own tabs because their cells carry no picture at all.
 */
enum class GalleryFilter(val label: String, val kinds: List<String>) {
    Visual("Media", listOf(AttachmentKind.IMAGE, AttachmentKind.VIDEO)),
    Documents("Docs", listOf(AttachmentKind.DOCUMENT)),
    Voice("Voice", listOf(AttachmentKind.VOICE)),
}

/**
 * One grid cell: the message it belongs to, and the same [BubbleAttachment] the bubble renders
 * from.
 */
data class GalleryEntry(val localId: String, val attachment: BubbleAttachment)

/**
 * One conversation's attachments as a grid.
 *
 * No request of its own, ever. No endpoint, no query parameter, no aggregation — this is a
 * second view over rows the device already holds, which is `localContiguityCheck`'s gapless
 * invariant put to a second use. The only network this screen touches is the lazy thumbnail
 * fetch a cell asks for as it scrolls on, which is the conversation's own
 * [AttachmentRepository.downloadThumb] and downloads no original.
 */
class GalleryViewModel(private val container: AppContainer, private val cid: String) : ViewModel() {

    private val _filter = MutableStateFlow(GalleryFilter.Visual)
    val filter: StateFlow<GalleryFilter> = _filter.asStateFlow()

    /**
     * Reset with the filter: a depth reached in one grouping means nothing in another, and
     * keeping it would open Voice already scrolled past its own end.
     */
    private val window = MutableStateFlow(PAGE)

    val entries: StateFlow<List<GalleryEntry>> = combine(_filter, window) { f, w -> f to w }
        .flatMapLatest { (f, w) -> container.attachments.galleryFlow(cid, f.kinds, w) }
        .map { rows -> rows.map { it.toEntry() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(GALLERY_STOP_TIMEOUT), emptyList())

    fun setFilter(value: GalleryFilter) {
        if (_filter.value == value) return
        _filter.value = value
        window.value = PAGE
    }

    /**
     * Called when the grid reaches its end. Idempotent under a burst of scroll callbacks:
     * raising a window that already covers everything returns the same rows.
     */
    fun loadMore() {
        window.value += PAGE
    }

    /**
     * The conversation's own lazy thumbnail fetch, unchanged — see
     * [ConversationViewModel.ensureThumbnail]. Safe on an evicted row, because the thumbnail
     * route reads `thumb_key` and is structurally incapable of a `410`.
     */
    fun ensureThumbnail(localId: String) {
        if (!requestedThumbs.add(localId)) return
        viewModelScope.launch {
            runCatching { container.attachments.downloadThumb(localId) }.onFailure {
                if (it is CancellationException) throw it
                requestedThumbs -= localId
            }
        }
    }

    private val requestedThumbs = mutableSetOf<String>()

    suspend fun decodeImage(path: String, maxEdge: Int): ImageBitmap? =
        runCatching { container.platform.media.image(path, maxEdge) }.getOrNull()

    /**
     * The bubble's dispatch, not a second one — see [openAttachment]. A picture opened here
     * and the same picture opened from its bubble reach the identical destination, and this
     * screen writes no viewer.
     */
    fun open(entry: GalleryEntry, onViewImage: (String) -> Unit) {
        viewModelScope.launch { openAttachment(container, entry.localId, entry.attachment, onViewImage) }
    }

    fun share(entry: GalleryEntry) {
        val path = entry.attachment.localPath ?: return
        viewModelScope.launch { runCatching { container.platform.media.share(path, entry.attachment.mime) } }
    }

    override fun onCleared() {
        container.platform.media.player.stop()
    }

    private companion object {
        const val PAGE = 60L
        const val GALLERY_STOP_TIMEOUT = 5_000L
    }
}

/**
 * The joined row as the grid's cell, through the same [attachmentState] derivation the bubble
 * uses — one rule, and no gallery-specific notion of what "held" means.
 */
private fun ConversationGallery.toEntry(): GalleryEntry = GalleryEntry(
    localId = local_id,
    attachment = BubbleAttachment(
        serverId = server_id,
        kind = kind,
        mime = mime,
        size = size,
        width = width,
        height = height,
        durationMs = duration_ms,
        blurhash = blurhash,
        state = attachmentState(local_path, evicted),
        localPath = local_path,
        thumbPath = thumb_path,
        filename = filename,
        animated = animated == 1L,
        borderless = borderless == 1L,
    ),
)

/**
 * A resolved member in the picker. Resolved, not typed: the picker only ever holds users `GET
 * /users?username=` returned, so creation cannot fail on an unknown name.
 */
data class MemberPick(val id: String, val username: String, val displayName: String, val avatarUrl: String? = null)

data class CreateGroupUi(
    val title: String = "",
    val avatarUrl: String = "",
    val lookup: String = "",
    val picked: List<MemberPick> = emptyList(),
    val busy: Boolean = false,
    val error: String? = null,
) {
    val titleError: String? get() = chat.skein.data.GroupTitle.validate(title)

    val avatarError: String? get() = chat.skein.data.GroupAvatar.validate(avatarUrl)

    val canCreate: Boolean get() = !busy && titleError == null && avatarError == null
}

class CreateGroupViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(CreateGroupUi())
    val ui: StateFlow<CreateGroupUi> = _ui.asStateFlow()

    /** One key per create attempt, held for the life of that attempt. */
    private var creationKey: String? = null

    fun setTitle(value: String) {
        _ui.value = _ui.value.copy(title = value, error = null)
    }

    fun setAvatarUrl(value: String) {
        _ui.value = _ui.value.copy(avatarUrl = value, error = null)
    }

    fun setLookup(value: String) {
        _ui.value = _ui.value.copy(lookup = value, error = null)
    }

    fun addPickedMember() {
        val query = _ui.value.lookup.trim()
        if (query.isEmpty() || _ui.value.busy) return
        _ui.value = _ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            val found = runCatching { container.users.findByUsername(query) }.getOrNull()
            // A null `username` is a provisional account, which the server already refuses to
            // resolve. Reported identically to "no such user", because the server's two 404s
            // are byte-identical and the client must not invent a distinction the
            // non-disclosure rule exists to remove.
            val username = found?.username
            _ui.value = when {
                found == null || username == null -> _ui.value.copy(busy = false, error = "No user called $query")

                _ui.value.picked.any { it.id == found.id } -> _ui.value.copy(busy = false, lookup = "")

                else -> _ui.value.copy(
                    busy = false,
                    lookup = "",
                    picked = _ui.value.picked + MemberPick(found.id, username, found.displayName ?: username, found.avatarUrl),
                )
            }
        }
    }

    fun removePickedMember(userId: String) {
        _ui.value = _ui.value.copy(picked = _ui.value.picked.filterNot { it.id == userId })
    }

    /**
     * Posts once, retrying a transient failure with the same key.
     *
     * "Transient" is the outbox's own classification — a timeout, a dropped connection, a `429`
     * or a `5xx` — and those are exactly the failures where the server may have committed a
     * group whose response never arrived.
     */
    fun create(onCreated: (String) -> Unit) {
        val ui = _ui.value
        if (!ui.canCreate) return
        val key = creationKey ?: Uuid.random().toString().also { creationKey = it }
        _ui.value = ui.copy(busy = true, error = null)
        viewModelScope.launch {
            var attempt = 0
            while (true) {
                attempt++
                val result = runCatching {
                    container.api.createGroup(
                        title = chat.skein.data.GroupTitle.normalise(ui.title),
                        usernames = ui.picked.map { it.username },
                        creationKey = key,
                        avatarUrl = chat.skein.data.GroupAvatar.normalise(ui.avatarUrl),
                    )
                }
                result.onSuccess { response ->
                    creationKey = null
                    // The response already carries everything a chat-list row and a header
                    // need, so the group is on screen before any delta runs.
                    container.conversations.applyOne(container.session.peek()?.userId.orEmpty(), response.conversation, response.users)
                    _ui.value = CreateGroupUi()
                    onCreated(response.conversation.id)
                }
                if (result.isSuccess) return@launch
                val failure = result.exceptionOrNull()
                if (failure is CancellationException) throw failure
                val terminal = failure is SkeinApiException && failure.outcome !is Outcome.Transient
                if (terminal || attempt >= CREATE_ATTEMPTS) {
                    if (terminal) creationKey = null
                    _ui.value = _ui.value.copy(busy = false, error = failure?.message ?: "Could not create the group")
                    return@launch
                }
                delay(CREATE_RETRY_MS)
            }
        }
    }

    private companion object {
        /**
         * One automatic retry. Beyond that the user is better placed to decide than a loop is
         * — and their retry reuses the same key, so it costs nothing to wait.
         */
        const val CREATE_ATTEMPTS = 2
        const val CREATE_RETRY_MS = 1_000L
    }
}

/**
 * A picked image as a streaming multipart part, for the two avatar uploads.
 *
 * Not through [chat.skein.media.MediaStaging]: staging exists to compress, thumbnail, BlurHash
 * and durably stage a message attachment for the outbox, and an avatar is none of those things
 * — it is not an attachment, has no thumbnail, binds to no message and is uploaded immediately
 * by a user who is watching. `source(path)` streams, so a 5 MB picture never lands on the heap
 * of a minSdk-24 device.
 */
private fun PickedMedia.toUploadPart(media: MediaPlatform) = UploadPart(size, mime) { media.source(path) }

data class MemberRow(
    val userId: String,
    val displayName: String,
    val username: String?,
    val role: String,
    val avatarUrl: String? = null,
    val about: String? = null,
    /**
     * The tombstone, read live off `rosterWithNames`'s own join — wins over [displayName],
     * [username], [avatarUrl] and [about] at render time. A departed member's earlier messages
     * still attribute to them through this same flag.
     */
    val deleted: Boolean = false,
) {
    val admin: Boolean get() = role == ADMIN

    private companion object {
        const val ADMIN = "admin"
    }
}

data class MemberListUi(
    val rows: List<MemberRow> = emptyList(),
    val title: String? = null,
    val avatarUrl: String? = null,
    val memberCount: Long = 0,
    /**
     * Gates the destructive actions in the UI. The server's guarded write is the real gate —
     * this is already stale by the time a request lands — but hiding an action the user cannot
     * perform is better than offering one that always fails.
     */
    val meAdmin: Boolean = false,
    /**
     * The reader's own user id, so a roster line can tell whether it is describing the reader.
     * The one control that turns on it is Remove, which the server refuses on the requester's
     * own row — see [chat.skein.ui.offersRemove] for the whole of that rule.
     *
     * Carried on the state rather than read from the session at the call site: the screen has
     * no session, and a second source for "who is this" is a second thing to get wrong.
     */
    val meId: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    /**
     * The group description. It rides the ROSTER response rather than the conversation row, so
     * it lives in view-model state and has no local column: this screen is the only surface
     * that renders it, and it arrives with the snapshot this screen already fetches on open.
     */
    val description: String? = null,
    /** The two permission flags, from the conversation row the delta owns. */
    val membersCanSend: Boolean = true,
    val membersCanEditInfo: Boolean = false,
    /**
     * True when this user may change the title, avatar and description: an admin always, any
     * member while [membersCanEditInfo]. The server's guarded write is the real gate —
     * [meAdmin]'s own caveat applies — but an affordance that always fails is worse than one
     * that is absent.
     */
    val meCanEditInfo: Boolean = false,
    /** The active invite code, admin-only and null until read (or when revoked). */
    val inviteCode: String? = null,
    /** True once the code has been fetched, so "no code" and "not yet asked" differ. */
    val inviteLoaded: Boolean = false,
    /**
     * The origin the invite link is built on, from `GET /config` beside the code.
     *
     * The ORIGIN and not the finished link, so [inviteCode] stays the single answer to "is
     * there a link at all" — the section builds the string it shows with
     * [chat.skein.data.inviteLinkFor], which turns a null here into the bare code.
     */
    val webUrl: String? = null,
)

/** Slot four of [MemberListViewModel]'s combine: this screen's own non-database state. */
private data class LocalGroupState(
    val busy: Boolean,
    val description: String?,
    val inviteCode: String?,
    val inviteLoaded: Boolean,
    val webUrl: String?,
)

class MemberListViewModel(private val container: AppContainer, private val cid: String) : ViewModel() {
    private val me = container.session.peek()?.userId.orEmpty()
    private val busy = MutableStateFlow(false)
    private val error = MutableStateFlow<String?>(null)

    /*
     * Three pieces of view-model state that are NOT in the database, deliberately. The
     * description arrives on the roster response and the invite code on its own admin-only
     * request; neither belongs in a local column, because this screen is the only reader and
     * both are re-fetched on every open.
     */
    private val describedBy = MutableStateFlow<String?>(null)
    private val invite = MutableStateFlow<String?>(null)
    private val inviteLoaded = MutableStateFlow(false)

    /**
     * The web origin, fetched with the code in [loadInvite] and cached for this screen's life.
     */
    private val webUrl = MutableStateFlow<String?>(null)

    val ui: StateFlow<MemberListUi> =
        combine(
            container.conversations.rosterFlow(cid),
            container.conversations.byIdFlow(cid),
            container.conversations.myParticipantFlow(cid, me),
            /*
             * Slot four carries `busy` AND the three pieces of screen-local state: they must be
             * inside the combine or a description that arrives with the roster would never
             * reach a recomposition. Packed rather than added as sources because `combine`
             * types five.
             */
            combine(busy, describedBy, invite, inviteLoaded, webUrl) { working, described, code, loaded, origin ->
                LocalGroupState(working, described, code, loaded, origin)
            },
            combine(error, container.conversations.profilesFlow(), container.blocks.blockedIdsFlow()) { e, p, b ->
                Triple(e, p.associateBy { it.id }, b)
            },
        ) { roster, conversation, mine, local, (failure, profiles, blockedIds) ->
            MemberListUi(
                rows = roster.map { row ->
                    val blocked = row.user_id in blockedIds
                    MemberRow(
                        userId = row.user_id,
                        // Falls back to the username and then to the id: a member added by a
                        // system message has a participant row before their profile arrives,
                        // and a row with no name is far better than no row. The NAME is never
                        // suppressed for a block — a row a user cannot identify is a row whose
                        // controls are useless, and hiding it would imply an invisibility this
                        // product does not provide.
                        displayName = row.display_name?.ifBlank { null } ?: row.username?.ifBlank { null } ?: row.user_id,
                        username = row.username,
                        role = row.role,
                        avatarUrl = if (blocked) null else row.avatar_url,
                        about = if (blocked) null else profiles[row.user_id]?.about,
                        deleted = row.deleted == 1L,
                    )
                },
                title = conversation?.title,
                avatarUrl = conversation?.avatar_url,
                memberCount = conversation?.member_count ?: 0,
                meAdmin = mine?.role == ADMIN,
                meId = me,
                busy = local.busy,
                error = failure,
                description = local.description,
                membersCanSend = (conversation?.members_can_send ?: 1L) != 0L,
                membersCanEditInfo = (conversation?.members_can_edit_info ?: 0L) != 0L,
                meCanEditInfo = mine?.role == ADMIN || (conversation?.members_can_edit_info ?: 0L) != 0L,
                inviteCode = local.inviteCode,
                inviteLoaded = local.inviteLoaded,
                webUrl = local.webUrl,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), MemberListUi())

    init {
        refresh()
    }

    /**
     * The roster snapshot, on every open.
     *
     * The membership system messages maintain the local roster between snapshots, but they are
     * a gap-narrower and not a source of truth — first-sight sync explicitly does not
     * guarantee complete history, so a kind this device never received leaves the roster
     * subtly wrong. Re-fetching here is what bounds that divergence at "the next time anyone
     * looks", and it is also why the create and add responses carrying `member_count = N` with
     * only the requester's row is not a problem worth a second endpoint.
     */
    fun refresh() {
        viewModelScope.launch {
            busy.value = true
            runCatching {
                val roster = container.api.participants(cid)
                container.conversations.applyRoster(cid, roster.participants, roster.users)
                describedBy.value = roster.description
            }.onFailure {
                if (it is CancellationException) throw it
                error.value = it.message
            }
            busy.value = false
        }
    }

    fun setRole(userId: String, role: String) = act { container.api.setParticipantRole(cid, userId, role) }

    fun addMember(username: String) = act { container.api.addParticipant(cid, username.trim().removePrefix("@")) }

    /**
     * Remove. The local roster is corrected by [refresh], never by an optimistic delete: the
     * participant table is a projection of the server's, and a local delete here would fight
     * the `member_removed` system message that is about to arrive.
     *
     * For the *removed* user, nothing happens on this device at all — their own devices lose
     * the conversation when their next delta names it in `removed`.
     */
    fun removeMember(userId: String) = act { container.api.removeParticipant(cid, userId) }

    /**
     * Report a member of this group, and then — if the reporter says so — block them.
     *
     * Not through [act], which is the one deviation on this screen and the reason is the
     * refetch: `act` re-reads the roster after every mutation because every other mutation on
     * this screen CHANGES the roster. A report changes nothing anybody can see, so refetching
     * would be a round trip whose only effect is to tell an observer that something happened
     * here.
     */
    suspend fun report(userId: String, reason: String, note: String?): Long? =
        runCatching { container.api.report(userId, reason, cid, null, note) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    /**
     * Block, offered after a report. The existing block with its existing meaning — set and
     * never toggle, so a retry after an uncertain answer cannot invert the intent.
     */
    fun block(userId: String) {
        viewModelScope.launch {
            runCatching { container.blocks.block(userId, container.platform.clock.nowMillis()) }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun setTitle(title: String) {
        val invalid = chat.skein.data.GroupTitle.validate(title)
        if (invalid != null) {
            error.value = invalid
            return
        }
        act { container.api.setGroupTitle(cid, chat.skein.data.GroupTitle.normalise(title)) }
    }

    fun setAvatar(url: String) {
        val invalid = chat.skein.data.GroupAvatar.validate(url)
        if (invalid != null) {
            error.value = invalid
            return
        }
        act { container.api.setGroupAvatar(cid, chat.skein.data.GroupAvatar.normalise(url)) }
    }

    /**
     * The description. Empty clears; the server normalises and is the authority on the
     * 2048-codepoint bound, so nothing is validated here — unlike the title, whose local check
     * exists because its rules are shared with the create-group screen.
     */
    fun setDescription(description: String) = act {
        container.api.setGroupDescription(cid, description.ifBlank { null })
        describedBy.value = container.api.participants(cid).description
    }

    /** One permission per call; the refresh carries the new flags back. */
    fun setPermission(setting: String, value: Boolean) = act {
        container.api.setGroupPermission(cid, setting, value)
        container.syncEngine.refreshConversations()
    }

    /**
     * The invite code, admin-only. Read on demand rather than with the roster: it is a secret,
     * and a screen that fetches it on every open would put it in memory for members who never
     * asked to see it.
     */
    fun loadInvite() {
        viewModelScope.launch {
            /*
             * The origin comes first and in its own runCatching. It is fetched here rather than
             * at startup for this section's own reason — a member who never opens it costs no
             * request — and it is kept separate from the code's fetch because the two failures
             * are not the same failure: no code is something to say out loud, while no origin
             * degrades the link to the bare code, which still joins from either client's paste
             * field. Folding them into one `runCatching` would let an unreachable `/config`
             * hide a code the admin came for.
             */
            if (webUrl.value == null) {
                webUrl.value = runCatching { container.api.runtimeConfig().webUrl }.getOrElse {
                    if (it is CancellationException) throw it
                    null
                }
            }
            runCatching { container.api.inviteCode(cid) }
                .onSuccess {
                    invite.value = it
                    inviteLoaded.value = true
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    error.value = it.message
                }
        }
    }

    /** Mints a FRESH code every time — "create" and "reset" are one verb. */
    fun resetInvite() = act { invite.value = container.api.resetInviteCode(cid) }

    fun revokeInvite() = act {
        container.api.revokeInviteCode(cid)
        invite.value = null
    }

    /**
     * Hand the invite link to the platform's share sheet.
     *
     * [chat.skein.platform.MediaPlatform.shareText] and not the file `share`: there is no file
     * here, and the seam is split precisely so this call carries no URI grant. The result is
     * dropped deliberately — a device with nothing to share to is an ordinary state, and Copy
     * sits beside the button, so an error line here would report a non-problem.
     */
    fun shareLink(link: String) {
        viewModelScope.launch { container.platform.media.shareText(link) }
    }

    /**
     * The group avatar by picture, which is what the member list now offers instead of a text
     * field the user had to paste a URL into.
     */
    fun uploadAvatar() {
        viewModelScope.launch {
            val picked = runCatching { container.platform.media.pickImage() }.getOrNull() ?: return@launch
            act {
                container.api.uploadGroupAvatar(cid, picked.toUploadPart(container.platform.media))
                container.syncEngine.refreshConversations()
            }
        }
    }

    /**
     * Leave.
     *
     * The success of this call is not the local delete. The conversation disappears when the
     * next conversation delta names it in `removed`, which is the single path both leaving and
     * being removed already take — and the only one that reaches the user's *other* devices,
     * which never made this call. Deleting locally here would be a second mechanism that is
     * right on one device and silently wrong on the rest.
     *
     * So: leave, then ask for a metadata delta, then navigate away.
     */
    fun leave(onLeft: () -> Unit) {
        viewModelScope.launch {
            busy.value = true
            error.value = null
            val outcome = runCatching {
                container.api.leaveGroup(cid)
                container.syncEngine.refreshConversations()
            }
            outcome.onFailure {
                if (it is CancellationException) throw it
                error.value = it.message
            }
            busy.value = false
            // Only on success: navigating away from a leave that did not happen would put the
            // user back on a chat list still holding the group, with no explanation.
            if (outcome.isSuccess) onLeft()
        }
    }

    /**
     * Every mutation is server-then-refetch. One shape, and no optimistic write that could
     * disagree with the system message following it.
     */
    private fun act(block: suspend () -> Unit) {
        viewModelScope.launch {
            busy.value = true
            error.value = null
            val outcome = runCatching { block() }
            outcome.onFailure {
                if (it is CancellationException) throw it
                error.value = it.message
            }
            busy.value = false
            if (outcome.isSuccess) refresh()
        }
    }

    private companion object {
        const val STOP_TIMEOUT = 5_000L
        const val ADMIN = "admin"
    }
}

data class SettingsUi(
    /**
     * The linked devices, and null until they have been read — including after a read that
     * failed.
     */
    val devices: List<WireDevice>? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /**
     * The signed-in profile, from the local `user` table — render-instant, delta-corrected.
     */
    val displayName: String? = null,
    val username: String? = null,
    val avatarUrl: String? = null,
    val about: String? = null,
    /** True for the moment after a successful save; the field label's "Saved" flash. */
    val profileSaved: Boolean = false,
    /**
     * Pause all: the instant this device stops being silent, or null when it is not paused.
     * Held as the instant, not as a boolean, for the same reason it is stored that way — and
     * because the screen has to show the end time, which a flag could not tell it.
     */
    val pausedUntil: Long? = null,
    /**
     * The device's global wallpaper default: a [SkeinWallpapers] id, or null for no background
     * — which is the initial state and the appearance the application has today.
     */
    val wallpaperDefault: String? = null,
    /**
     * Who may read this user's presence: `everyone` or `nobody`, and null until the screen has
     * been able to read it.
     *
     * Null rather than a default, because guessing would be the one dangerous thing this row
     * can do: a control that showed "everyone" while the account was set to "nobody" would
     * tell the user their presence is visible when it is not. Enforcement is server-side, so
     * nothing at all depends on this copy — a stale value here is cosmetic and corrects on the
     * next open.
     */
    val presenceVisibility: String? = null,
    /**
     * Read receipts: whether this user discloses read state in their DMs. Null until read, for
     * [presenceVisibility]'s reason exactly — a control asserting "on" while the account says
     * off would tell the user their reading is visible when it is not.
     */
    val readReceipts: Boolean? = null,
    /**
     * Whether a two-step PIN is armed. Null until read; there is no call anywhere that returns
     * the PIN itself, so this boolean is the whole of what any screen can know about it.
     */
    val pinArmed: Boolean? = null,
    /**
     * The id the server returned for a submitted problem report, or null when none has been
     * sent on this visit.
     *
     * Held rather than merely flashed because the id is the only thing that makes the report
     * findable afterwards — support greps it, the user quotes it — and a tick that faded would
     * leave the user with nothing to quote. It is not persisted: `refresh()` rebuilds this
     * state whenever the hub is re-entered, which is the right lifetime for a receipt shown
     * once, and the endpoint's three-an-hour limit means a second send in the same visit is a
     * duplicate rather than a retry.
     */
    val reportId: Long? = null,
    /**
     * Where the browser client lives — `/config`'s `web_url`.
     *
     * The one value the profile link cannot be built without, and null is a real state: an
     * older server does not send it and a request that failed did not read it, in which case
     * Profile shows no link and no QR rather than one built against a guessed host. A link
     * pointing at the wrong domain is worse than no link — it is a link the reader hands to
     * somebody else.
     */
    val webUrl: String? = null,
    /**
     * Force relay: whether every call from this handset must go through the TURN relay.
     *
     * A plain `Boolean`, not the `Boolean?` its neighbours on the Privacy page are, and the
     * difference is where the truth lives. [readReceipts] and [presenceVisibility] are the
     * ACCOUNT's, read over the network, so null means "this device could not ask" and a default
     * would be a claim. This one is read out of this device's own key/value table, which cannot
     * fail to answer: absent is off, off is the initial state, and there is no third thing it
     * could be.
     */
    val forceRelayCalls: Boolean = false,
    /**
     * Delete account: true while the request is in the air, so the confirmation's confirm
     * action disables against a double tap.
     *
     * A field of its own rather than the page's shared [busy] — that one is cleared by
     * [dismissError] on every page ENTRY, and the confirmation is a dialog that stays open over
     * the hub rather than a page a reader can leave and return to; sharing the flag would let
     * an unrelated page's `refresh()` silently end this in-flight request's spinner.
     */
    val deletingAccount: Boolean = false,
    /**
     * The confirmation's own refusal, as a resource rather than a message — [pinError]'s own
     * reason: `delete_account_failed` is the one sentence any outcome short of `204`/`401`
     * gets, and translating it once here is cheaper and more honest than showing the raw
     * envelope.
     */
    val deleteAccountError: StringResource? = null,
)

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(SettingsUi())
    val ui: StateFlow<SettingsUi> = _ui.asStateFlow()

    /**
     * What Help shows, and what a problem report carries.
     *
     * A plain `val` rather than a [SettingsUi] field because it cannot change while the
     * process lives — it is the build — and a field would have to be threaded through both
     * arms of [refresh] to say so. The platform answers `"unknown"` where it has no build
     * metadata (the JVM target, every unit test), which is an honest answer rather than a
     * stub: a report from a build that cannot name itself is still worth having.
     */
    val appVersion: String get() = container.platform.appVersion

    /** Help › Version's Update: through this install's own channel. */
    fun startUpdate(downloadUrl: String?) = container.platform.updates.start(downloadUrl)

    /** Whether that Update can do anything on this install. */
    fun updateStartable(state: UpdateState): Boolean = AppUpdate.updateStartable(state, container.platform.updates.viaPlay)

    /**
     * What the app knows about its own version, straight off [AppContainer].
     *
     * A passthrough rather than a [SettingsUi] field, for [appVersion]'s reason carried one
     * step further: this screen neither loads it nor can change it. It is refreshed by
     * `UpdateGate` on every foreground, above the whole navigation graph, so a settings visit
     * reads whatever the last refresh decided rather than asking again.
     */
    val updateState: StateFlow<chat.skein.data.UpdateState> get() = container.updateState

    /**
     * Every listed pack for Settings › Help › Acknowledgements,
     * [ConversationViewModel.stickerPacks]'s own local-mirror read — the page opens offline
     * and shows the last known catalog, with [refreshAcknowledgements] behind it.
     */
    val stickerPacks = container.stickers.packsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), emptyList())

    fun refreshAcknowledgements() {
        viewModelScope.launch { container.stickers.refresh() }
    }

    /**
     * The profile QR — the platform's encoder, reached through the ViewModel because a screen
     * does not hold an [chat.skein.AppContainer].
     *
     * Not a [SettingsUi] field and not suspending, for [appVersion]'s reason plus one of its
     * own: the encode is arithmetic over a forty-byte string and it depends on a pixel size
     * only the composition knows, so a state field would have to be filled by the screen it is
     * read by. The caller `remember`s the result keyed on the link and the size.
     */
    fun qrCode(text: String, sizePx: Int): ImageBitmap? = container.platform.qr.encode(text, sizePx)

    /**
     * Hand the profile link to the platform's share sheet.
     *
     * Deliberately the same two lines as [MemberListViewModel.shareLink], reaching the same
     * [chat.skein.platform.MediaPlatform.shareText]: this product has exactly one kind of
     * shareable link and it must behave the same wherever it is offered, so the group invite
     * and the profile link differ in what they carry and in nothing else.
     */
    fun shareLink(link: String) {
        viewModelScope.launch { container.platform.media.shareText(link) }
    }

    fun refresh() {
        _ui.value = _ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            val me = container.session.peek()?.userId?.let { id ->
                container.write.write { container.db.userQueries.byId(id).executeAsOneOrNull() }
            }
            // Read before the network call and applied to both arms: a device list that failed
            // to load is no reason to stop telling the user why their phone is quiet — and the
            // wallpaper default rides the same rule, being a device preference that has
            // nothing to do with whether the network answered.
            val paused = loadPausedUntil()
            val wallpaper = container.session.get(chat.skein.data.SyncKeys.WALLPAPER_DEFAULT)
            _ui.value = _ui.value.copy(
                displayName = me?.display_name,
                username = me?.username,
                avatarUrl = me?.avatar_url,
                about = me?.about,
            )
            _ui.value = _ui.value.copy(forceRelayCalls = loadForceRelayCalls())
            // Read when Privacy opens, and its own failure is not the page's: a visibility
            // this device could not read stays null, which draws the row without a selection
            // rather than asserting one.
            val visibility = runCatching { container.api.presenceVisibility() }.getOrNull()
            val receipts = runCatching { container.api.readReceipts() }.getOrNull()
            val pinRead = runCatching { container.api.pinArmed() }.getOrNull()
            // The value the App lock page's recommendation reads, in both sessions — kept as
            // this handset last learned it.
            pinRead?.let { rememberTwoStep(it) }
            // And the one this row falls back to when the read fails: the decoy's read always
            // fails at the guard, and "Off" there, over a Two-step PIN the real session knows
            // is on, contradicted the App lock page beside it.
            val pinArmed = pinRead ?: storedTwoStepPin(container)
            val webUrl = runCatching { container.api.runtimeConfig().webUrl }.getOrNull()
            runCatching { container.devices.list() }
                .onSuccess {
                    _ui.value = SettingsUi(
                        it,
                        busy = false,
                        displayName = me?.display_name,
                        username = me?.username,
                        avatarUrl = me?.avatar_url,
                        about = me?.about,
                        pausedUntil = paused,
                        wallpaperDefault = wallpaper,
                        presenceVisibility = visibility,
                        readReceipts = receipts,
                        pinArmed = pinArmed,
                        webUrl = webUrl,
                        // Carried across explicitly, and only because this arm builds a fresh
                        // `SettingsUi` rather than copying the one on screen: every default in
                        // that constructor lands here, and the default for this is false.
                        forceRelayCalls = _ui.value.forceRelayCalls,
                        // Carried across for the identical reason: a delete already in flight
                        // when a refresh happens to land must not have its `deletingAccount`
                        // reset to this constructor's `false` default — that silently
                        // re-enables the confirm button on a request already sent — and a
                        // just-shown `deleteAccountError` must not vanish under the reader
                        // mid-read.
                        deletingAccount = _ui.value.deletingAccount,
                        deleteAccountError = _ui.value.deleteAccountError,
                    )
                }
                .onFailure {
                    _ui.value = _ui.value.copy(
                        busy = false,
                        error = it.message,
                        devices = null,
                        displayName = me?.display_name,
                        username = me?.username,
                        avatarUrl = me?.avatar_url,
                        about = me?.about,
                        pausedUntil = paused,
                        wallpaperDefault = wallpaper,
                        presenceVisibility = visibility,
                        readReceipts = receipts,
                        pinArmed = pinArmed,
                        webUrl = webUrl,
                    )
                }
            runCatching { container.blocks.refresh() }
        }
    }

    /**
     * Settings > Privacy: whom this user has blocked.
     *
     * Straight off the local mirror, so it renders offline and re-renders the moment a display
     * name or avatar arrives on a later delta — the query's `LEFT JOIN user` registers this
     * Flow against `user` as well, so there is no cache here to invalidate.
     */
    val blocked: StateFlow<List<AllBlocks>?> =
        container.blocks.allFlow().stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT), null)

    /**
     * Unblock, from the Privacy list.
     *
     * Clear, not toggle, and idempotent on both sides: the row goes whether or not it was
     * there. Nothing is re-delivered and nothing needs to be — the suppression of a blocked
     * user's avatar and about text was a presentation decision by this client from this list,
     * so removing the row is the whole of the reversal and it is instant.
     */
    fun unblock(userId: String) {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, error = null)
            runCatching { container.blocks.unblock(userId) }
                .onFailure { if (it is CancellationException) throw it else _ui.value = _ui.value.copy(error = it.message) }
            _ui.value = _ui.value.copy(busy = false)
        }
    }

    /**
     * The stored end instant, or null when there is no pause or it has already elapsed.
     *
     * The expiry comparison lives here as well as at post time because both readers must
     * agree: a screen that still says "paused until 09:00" at ten past nine describes a
     * silence that ended, which is the same confusion this control exists to prevent, only
     * inverted. Nothing clears the key on expiry — there is deliberately nothing to run.
     */
    private suspend fun loadPausedUntil(): Long? = container.session
        .get(chat.skein.data.SyncKeys.NOTIFICATIONS_PAUSED_UNTIL)
        ?.toLongOrNull()
        ?.takeIf { it > container.platform.clock.nowMillis() }

    /** "Protect my IP in calls" as this device has it. */
    private suspend fun loadForceRelayCalls(): Boolean = container.session.get(chat.skein.data.SyncKeys.FORCE_RELAY_CALLS) == "1"

    /**
     * Flip force relay for this handset.
     *
     * `pauseNotifications`'s mechanism exactly, and `setWallpaperDefault`'s: a write to
     * `sync_state` and no request at all, because the setting is device-local by construction —
     * nothing to send, nothing to synchronise, no conflict rule to write, and the user's other
     * devices go on calling exactly as they were.
     */
    fun setForceRelayCalls(on: Boolean) {
        viewModelScope.launch {
            val key = chat.skein.data.SyncKeys.FORCE_RELAY_CALLS
            if (on) container.session.put(key, "1") else container.session.remove(key)
            _ui.value = _ui.value.copy(forceRelayCalls = on)
        }
    }

    /**
     * Pause all for [durationMs].
     *
     * Writes the instant it ends to this device's own key/value store, and issues no request:
     * presentation is device-local, so there is nothing here to send, nothing to synchronise,
     * and the user's other devices go on alerting exactly as they were.
     */
    fun pauseNotifications(durationMs: Long) {
        viewModelScope.launch {
            val until = container.platform.clock.nowMillis() + durationMs
            container.session.put(chat.skein.data.SyncKeys.NOTIFICATIONS_PAUSED_UNTIL, until.toString())
            _ui.value = _ui.value.copy(pausedUntil = until)
        }
    }

    /**
     * Ends a pause early. Removing the key restores alerting on the next post with no catch-up
     * of any kind: what arrived while the device was quiet was delivered, stored and counted
     * at the time, and is left exactly as it is.
     */
    fun resumeNotifications() {
        viewModelScope.launch {
            container.session.remove(chat.skein.data.SyncKeys.NOTIFICATIONS_PAUSED_UNTIL)
            _ui.value = _ui.value.copy(pausedUntil = null)
        }
    }

    /** The one row into the platform's own per-category settings; the app duplicates none. */
    fun openNotificationChannelSettings() = container.notifier.openChannelSettings()

    /**
     * Settings > Privacy: who may read this user's presence.
     *
     * Set, not toggle, and the stored value comes back from the `PUT` — the same anti-toggle
     * rule `PUT /blocks/{id}` carries, for the same reason: a client retrying after an
     * uncertain response must never invert the user's intent, which for a privacy control is
     * the worst failure available.
     */
    fun setPresenceVisibility(visibility: String) {
        _ui.value = _ui.value.copy(presenceVisibility = visibility, error = null)
        viewModelScope.launch {
            runCatching { container.api.setPresenceVisibility(visibility) }
                .onSuccess { _ui.value = _ui.value.copy(presenceVisibility = it) }
                .onFailure { _ui.value = _ui.value.copy(error = it.message) }
        }
    }

    /**
     * Read receipts, [setPresenceVisibility]'s shape exactly: set rather than toggle,
     * optimistic then corrected by the stored value the server echoes, and a failure surfaces
     * as the page's error rather than silently leaving the switch lying about the account.
     */
    fun setReadReceipts(enabled: Boolean) {
        _ui.value = _ui.value.copy(readReceipts = enabled, error = null)
        viewModelScope.launch {
            runCatching { container.api.setReadReceipts(enabled) }
                .onSuccess { _ui.value = _ui.value.copy(readReceipts = it) }
                .onFailure { _ui.value = _ui.value.copy(error = it.message) }
        }
    }

    /**
     * Arm or change the two-step PIN. The screen validates six digits before calling, and the
     * server refuses anything else — both, because the client's check is a courtesy and the
     * server's is the rule.
     */
    fun setPin(pin: String) {
        _ui.value = _ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            runCatching { container.api.setPin(pin) }
                .onSuccess {
                    rememberTwoStep(true)
                    _ui.value = _ui.value.copy(busy = false, pinArmed = true)
                }
                .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
        }
    }

    /** Disarm. No current-PIN ceremony: an unlocked signed-in phone can always do this. */
    fun clearPin() {
        _ui.value = _ui.value.copy(busy = true, error = null)
        viewModelScope.launch {
            runCatching { container.api.clearPin() }
                .onSuccess {
                    rememberTwoStep(false)
                    _ui.value = _ui.value.copy(busy = false, pinArmed = false)
                }
                .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
        }
    }

    private suspend fun rememberTwoStep(armed: Boolean) = rememberTwoStepPin(container, armed)

    /**
     * Set or clear the device's global wallpaper default.
     *
     * `sync_state`, `pauseNotifications`'s mechanism exactly, and for the same reason: this is
     * presentation on this handset, so there is nothing to send, nothing to synchronise and no
     * conflict rule to write — the user's other devices go on looking exactly as they did. A
     * clear is a [SessionStore.remove] rather than an empty string, on that method's own rule
     * that absent and empty are different values in this table.
     */
    fun setWallpaperDefault(wallpaperId: String?) {
        viewModelScope.launch {
            val key = chat.skein.data.SyncKeys.WALLPAPER_DEFAULT
            if (wallpaperId == null) container.session.remove(key) else container.session.put(key, wallpaperId)
            _ui.value = _ui.value.copy(wallpaperDefault = wallpaperId)
        }
    }

    /** The one profile write, carrying both fields. */
    fun saveProfile(displayName: String, about: String) {
        if (displayName.isBlank()) return
        _ui.value = _ui.value.copy(busy = true, error = null, profileSaved = false)
        viewModelScope.launch {
            runCatching { container.api.updateProfile(displayName.trim(), about.trim().ifBlank { null }) }
                .onSuccess { user ->
                    val u = user.toLocal()
                    val deleted = if (u.deleted) 1L else 0L
                    container.write.write {
                        container.db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, deleted)
                    }
                    _ui.value = _ui.value.copy(busy = false, displayName = u.displayName, about = u.about, profileSaved = true)
                }
                .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
        }
    }

    /**
     * Set the avatar from the photo picker.
     *
     * `MediaPlatform.pickImage()` already exists, so this needs no new platform method, no new
     * `expect`/`actual` and no new permission: the photo picker hands back a content URI the
     * app may read, which is the whole reason there is no `READ_MEDIA_IMAGES` in the manifest.
     * A null return is the user cancelling, and a cancel is not an error, not a spinner and not
     * a request.
     */
    fun setAvatar() {
        _ui.value = _ui.value.copy(busy = true, error = null, profileSaved = false)
        viewModelScope.launch {
            val picked = runCatching { container.platform.media.pickImage() }.getOrNull()
            if (picked == null) {
                _ui.value = _ui.value.copy(busy = false)
                return@launch
            }
            applyUser { container.api.uploadAvatar(picked.toUploadPart(container.platform.media)) }
        }
    }

    fun clearAvatar() {
        _ui.value = _ui.value.copy(busy = true, error = null, profileSaved = false)
        viewModelScope.launch { applyUser { container.api.clearAvatar() } }
    }

    /**
     * Both avatar writes land here, because they differ only in which request they make: both
     * answer the presented user, exactly as `PATCH /me/profile` does, so both go through the
     * same `upsertUser` the display-name save already uses.
     */
    private suspend fun applyUser(request: suspend () -> WireUser) {
        runCatching { request() }
            .onSuccess { user ->
                val u = user.toLocal()
                container.write.write {
                    container.db.userQueries.upsertUser(u.id, u.username, u.displayName, u.avatarUrl, u.about, if (u.deleted) 1L else 0L)
                }
                _ui.value = _ui.value.copy(busy = false, avatarUrl = u.avatarUrl, profileSaved = true)
            }
            .onFailure { _ui.value = _ui.value.copy(busy = false, error = it.message) }
    }

    fun revoke(deviceId: String) {
        viewModelScope.launch {
            runCatching { container.devices.revoke(deviceId) }
            if (container.session.peek() == null) container.routeTo(chat.skein.Route.Auth) else refresh()
        }
    }

    /** Settings > Help > Report a problem. */
    fun reportProblem(note: String) {
        _ui.value = _ui.value.copy(busy = true, error = null, reportId = null)
        viewModelScope.launch {
            runCatching {
                container.api.problemReport(
                    note = note.trim().ifBlank { null },
                    entries = listOf(
                        ProblemReportEntry(level = "info", event = "problem.report", at = container.platform.clock.nowMillis()),
                    ),
                    appVersion = container.platform.appVersion,
                    platform = PLATFORM,
                    osVersion = container.platform.osVersion,
                )
            }
                .onSuccess { _ui.value = _ui.value.copy(busy = false, reportId = it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    _ui.value = _ui.value.copy(busy = false, error = it.message)
                }
        }
    }

    /**
     * Forget the failure the last write reported, because it belonged to a page the reader has
     * left.
     *
     * One ViewModel serves all eight settings destinations, so [SettingsUi.error] is one field
     * shared by eight pages: a refused unblock on Blocked would otherwise still be on screen
     * under Help's version row, attached to nothing the reader can see. Every write already
     * clears it on its way in — this is for the reader who opens a page and writes nothing.
     * `SkeinApp`'s `settingsViewModel` calls it once per page entry, which is the one place
     * that knows a page was entered.
     */
    fun dismissError() {
        if (_ui.value.error != null) _ui.value = _ui.value.copy(error = null)
    }

    /**
     * Sign out: revoke this device on the server, then clear locally — and clear regardless,
     * which is [chat.skein.data.DeviceRepository.signOut]'s own rule and where the short
     * timeout lives. Routing to Auth is unconditional for the same reason: a user who cannot
     * reach the server must still be able to leave.
     */
    fun signOut() {
        viewModelScope.launch {
            container.devices.signOut()
            container.routeTo(chat.skein.Route.Auth)
        }
    }

    /**
     * Delete account: [confirm] is sent exactly as the field held it —
     * [chat.skein.data.DeviceRepository.deleteAccount] is where `204`/`401` both become
     * [chat.skein.data.SessionStore.endSession] and nothing else does.
     *
     * On success, routing to Auth is unconditional and immediate, [signOut]'s own reason: the
     * departure already ran inside the repository call, so there is nothing left to wait on. On
     * any other outcome the account and the local store are untouched, and this sets
     * [SettingsUi.deleteAccountError] rather than clearing the confirmation, so the dialog
     * stays open for a retry with the same typed text.
     */
    fun deleteAccount(confirm: String) {
        _ui.value = _ui.value.copy(deletingAccount = true, deleteAccountError = null)
        container.appScope.launch {
            runCatching { container.devices.deleteAccount(confirm) }
                .onSuccess {
                    _ui.value = _ui.value.copy(deletingAccount = false)
                    container.routeTo(chat.skein.Route.Auth)
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    _ui.value = _ui.value.copy(deletingAccount = false, deleteAccountError = Res.string.delete_account_failed)
                }
        }
    }

    fun dismissDeleteAccountError() {
        if (_ui.value.deleteAccountError != null) _ui.value = _ui.value.copy(deleteAccountError = null)
    }

    private companion object {
        const val STOP_TIMEOUT = 5_000L

        /** The same word [DeviceRegistration] registers this client under. */
        const val PLATFORM = "android"
    }
}

/**
 * The App lock page's state, for either session: one screen renders both, and [decoySession] is
 * the only thing that tells them apart. Every other field means the identical thing in both:
 * [armed] is always true on this page once a PIN exists,
 * [hasDecoy]/[fingerprintTarget]/[relockTimeoutMillis] are the same handset facts a real or a
 * decoy re-auth reads, and the screen decides what to DRAW from [decoySession] rather than from
 * a second copy of the data.
 */
data class AppLockUi(
    val busy: Boolean = false,
    /**
     * A wrong re-authentication (`app_lock_wrong`) or a collision (`app_lock_must_differ`) —
     * [pinError]'s own shape, reused rather than duplicated.
     */
    val error: StringResource? = null,
    /**
     * The lockout's deadline on the monotonic clock, set by a `LockedOut` re-authentication. A
     * deadline and not a remaining time, so the screen can count down through
     * [AppLockViewModel.lockoutRemainingMillis] and clear the line at zero.
     */
    val lockedOutUntil: Long? = null,
    /**
     * The remaining wait when the lockout was reported — kept for callers that only need to
     * know one happened.
     */
    val lockedOutMillis: Long? = null,
    /**
     * A one-time confirmation line with nothing to do with [error] — currently only
     * `app_lock_second_added_fingerprint`. Cleared by [AppLockViewModel.dismissNotice] or by
     * the next action.
     */
    val notice: StringResource? = null,
    val done: StringResource? = null,
    /**
     * Which page this is, following [chat.skein.AppContainer.lockState] LIVE: a page left open
     * across a relock into the decoy must read as the decoy's, and its guards must answer for
     * the session that is open now.
     */
    val decoySession: Boolean = false,
    /**
     * Null until [AppLockViewModel.refresh] answers once — the page draws nothing, not a false
     * "Off", for the frame before the first local read lands.
     */
    val armed: Boolean? = null,
    /**
     * Whether the real session has a second PIN configured — decides "Add a second PIN" vs
     * "Change / remove the second PIN". Meaningless, and never drawn, in [decoySession].
     */
    val hasDecoy: Boolean = false,
    /**
     * `0L` (Immediately, the default), `60_000L`, or `300_000L` — one handset value, identical
     * in both sessions.
     */
    val relockTimeoutMillis: Long = 0L,
    val biometricAvailability: AppLockBiometricAvailability = AppLockBiometricAvailability.NoHardware,
    /**
     * `al_bio`, typed — `null` covers both "off" and "reset"; see [fingerprintReset] for
     * which.
     */
    val fingerprintTarget: AppLockSlot? = null,
    val fingerprintReset: Boolean = false,
    val fingerprintSettling: Boolean = false,
    /**
     * Whether the account's Two-step PIN is armed, for the recommendation line
     * (`app_lock_recommend_pin`) shown while it is off. Read from one local value,
     * [chat.skein.data.SyncKeys.TWO_STEP_ARMED], in both sessions — the real session refreshes
     * that value from the server; the decoy's read would be refused, so it never decides
     * anything. `null` (never learned) shows the line: the fail-towards-recommending-it
     * direction.
     */
    val twoStepPinArmed: Boolean? = null,
)

/**
 * The account's Two-step PIN as this handset last learned it. Written only from the real
 * session, which is the only one whose read succeeds.
 */
internal suspend fun rememberTwoStepPin(container: AppContainer, armed: Boolean) {
    runCatching { container.session.put(chat.skein.data.SyncKeys.TWO_STEP_ARMED, if (armed) "1" else "0") }
        .onFailure { if (it is CancellationException) throw it }
}

private suspend fun storedTwoStepPin(container: AppContainer): Boolean? =
    when (container.session.get(chat.skein.data.SyncKeys.TWO_STEP_ARMED)) {
        "1" -> true
        "0" -> false
        else -> null
    }

/**
 * The time left on a lockout whose deadline is [until] on the monotonic clock, or `null` once
 * it has run out — one rule for the App lock page and the lock screen.
 */
internal fun lockoutRemaining(until: Long?, nowElapsed: Long): Long? = until?.let { it - nowElapsed }?.takeIf { it > 0 }

class AppLockViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(AppLockUi(decoySession = container.lockState.value == LockState.Decoy))
    val ui: StateFlow<AppLockUi> = _ui.asStateFlow()

    init {
        // Follow the session live. A relock covers the page with the overlay and a decoy
        // unlock replaces the stack, so in practice the page is gone first — this is the guard
        // for the frames in between and for any path that keeps it composed.
        viewModelScope.launch {
            container.lockState.collect { lock ->
                val decoy = lock == LockState.Decoy
                if (_ui.value.decoySession != decoy) _ui.update { it.copy(decoySession = decoy) }
                // Anything may change under the lock (its own probe can turn fingerprint
                // unlock off), and the page an unlock composes again must not draw what it
                // read before, even for one frame. Its start re-reads and clears this.
                if (lock == LockState.Locked && !_ui.value.fingerprintSettling) _ui.update { it.copy(fingerprintSettling = true) }
            }
        }
        refresh()
    }

    /**
     * Which session is open NOW — what every guard and every re-authentication answers for.
     */
    private fun decoyNow(): Boolean = container.lockState.value == LockState.Decoy

    /**
     * Reads the page. Local facts first, published before any network: a captive portal must
     * not leave an armed owner looking at "Turn on app lock" for 30 s, and the decoy — whose
     * network read is refused at once — must not draw faster than the real page. The
     * fingerprint key is probed each time the page opens, in either session, so a fingerprint
     * added while the app was unlocked shows the reset line here and not only after an unlock
     * attempt fails.
     */
    fun refresh() {
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val appLock = container.appLock
            if (appLock.fingerprintTarget() != null) appLock.probeFingerprint()
            val armed = appLock.isArmed()
            val hasDecoy = appLock.hasDecoy()
            val relockMillis = appLock.relockTimeoutMillis()
            val target = appLock.fingerprintTarget()
            val reset = appLock.fingerprintWasReset()
            val twoStep = storedTwoStepPin(container)
            // A lockout already running — or one this page's own last change started — is
            // shown on the page, not first on the next lock screen.
            val lockout = appLock.lockoutRemainingMillis()
            _ui.update {
                it.copy(
                    busy = false,
                    lockedOutMillis = lockout,
                    lockedOutUntil = lockout?.let { container.platform.monotonicClock.elapsedRealtimeMillis() + it },
                    armed = armed,
                    hasDecoy = hasDecoy,
                    relockTimeoutMillis = relockMillis,
                    biometricAvailability = appLock.biometricAvailability,
                    fingerprintTarget = target,
                    fingerprintReset = reset,
                    fingerprintSettling = false,
                    twoStepPinArmed = twoStep,
                )
            }
            // The real session refreshes the stored value; the page redraws only if it moved.
            // Skipped under decoy rather than sent and refused — the guard would refuse it,
            // and "never issued" is the stronger of the two.
            if (!decoyNow()) {
                runCatching { container.api.pinArmed() }.getOrNull()?.let { armed ->
                    rememberTwoStepPin(container, armed)
                    if (_ui.value.twoStepPinArmed != armed) _ui.update { it.copy(twoStepPinArmed = armed) }
                }
            }
        }
    }

    /** The init's [refresh] covers the page's first appearance; every later one re-reads. */
    @Volatile
    private var shownOnce = false

    /**
     * The page became visible again: back from the phone's Settings, or returned to by an
     * unlock. Anything may have changed while it was away — a fingerprint enrolled or the last
     * one removed, and the lock screen's own probe turning fingerprint unlock off — so it
     * re-probes the key and re-reads every row, in either session. The first call is the
     * appearance [refresh] in `init` already read.
     */
    fun onVisible() {
        if (!shownOnce) {
            shownOnce = true
            return
        }
        // Before the re-read, not after it: the frame drawn meanwhile shows no fingerprint row
        // rather than the old one.
        _ui.update { it.copy(fingerprintSettling = true) }
        refresh()
    }

    fun dismissNotice() {
        if (_ui.value.notice != null) _ui.update { it.copy(notice = null) }
    }

    /**
     * What is left of the lockout the page last reported, on the monotonic clock — `null` once
     * it has run out. The screen ticks this once a second.
     */
    fun lockoutRemainingMillis(): Long? =
        lockoutRemaining(_ui.value.lockedOutUntil, container.platform.monotonicClock.elapsedRealtimeMillis())

    /**
     * "Turn on" — only reachable while [AppLockUi.armed] is false, so there is no existing PIN
     * to re-authenticate against; the screen has already checked the two entries match before
     * calling this.
     */
    fun turnOn(pin: String) {
        if (container.lockState.value != LockState.Off) return
        // Busy BEFORE the launch, in every action here: the Done button disables on the tap
        // itself, so a second tap cannot queue a second call behind the first.
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            // `set()` is a fresh lock: new salt, a filler over any second PIN, the lockout
            // reset. So it runs only over NO lock — never over one armed since this page last
            // read, and never as a free lockout reset.
            if (!container.appLock.isArmed()) {
                container.appLock.set(pin)
                container.armedFromSettings()
            }
            refresh()
        }
    }

    /**
     * "Change app lock PIN" in either session: [chat.skein.data.AppLockRepository .changeReal]
     * re-authenticates against slot 0 in the real session,
     * [chat.skein.data.AppLockRepository.changeDecoy] against slot 1 in the decoy session — the
     * one place this page's two sessions genuinely run different repository calls, because a
     * decoy session editing its own PIN must never touch, or even re-authenticate against, slot
     * 0.
     */
    fun changePin(current: String, new: String) {
        // No session is open under the lock screen, so no change may be made from a page it
        // covers — [act]'s own first rule.
        if (container.lockState.value == LockState.Locked) return
        _ui.update { it.copy(busy = true, error = null, lockedOutMillis = null, lockedOutUntil = null, done = null) }
        viewModelScope.launch {
            val result = if (decoyNow()) {
                container.appLock.changeDecoy(current, new)
            } else {
                container.appLock.changeReal(current, new)
            }
            applyChangeResult(result) {
                _ui.update { it.copy(done = Res.string.app_lock_changed) }
                refresh()
            }
        }
    }

    /**
     * "Lock the app" — [raw] is `null`/`"1m"`/`"5m"`. Every change on this page sits behind
     * the calling session's own re-authentication, this control included: it is the lock's
     * only remaining protection once a session is already open, and the App lock page is
     * otherwise reachable by anyone holding an unlocked phone.
     */
    fun setRelockTimeout(currentPin: String, raw: String?) {
        act(currentPin) {
            container.appLock.setRelockTimeout(raw)
            // Takes effect in THIS process at once, not only on the next real unlock — the
            // Settings row that just wrote it is exactly the case
            // `refreshRelockTimeoutCache`'s own docblock names.
            container.refreshRelockTimeoutCache()
            refresh()
        }
    }

    /**
     * "Add a second PIN" and "Change the second PIN" are one repository call:
     * [chat.skein.data.AppLockRepository.setDecoy] always overwrites slot 1 outright, real
     * session only, so there is no old decoy value this needs and no reason for two methods —
     * only [AppLockUi.hasDecoy] tells the two rows apart on screen.
     */
    fun setSecondPin(currentRealPin: String, decoy: String) {
        act(currentRealPin, realOnly = true) {
            when (val result = container.appLock.setDecoy(decoy)) {
                AppLockChangeResult.Success -> {
                    val note = if (_ui.value.fingerprintTarget == AppLockSlot.Real) {
                        Res.string.app_lock_second_added_fingerprint
                    } else {
                        null
                    }
                    refresh()
                    _ui.update { it.copy(notice = note) }
                }

                AppLockChangeResult.Collision -> fail(Res.string.app_lock_must_differ)

                // Unreachable from this page (armed is a precondition of showing the row at
                // all) — treated as a generic refusal rather than a crash if it ever is.
                AppLockChangeResult.NotArmed, AppLockChangeResult.CurrentWrong -> fail(Res.string.app_lock_wrong)

                is AppLockChangeResult.LockedOut -> lockedOut(result.remainingMillis)
            }
        }
    }

    /**
     * "Remove the second PIN" — real session only. Turns fingerprint unlock off too when it
     * targeted the decoy, and [chat.skein.data.AppLockRepository.removeDecoy] itself is what
     * does that; this method only re-authenticates first. The screen reads
     * [AppLockUi.fingerprintTarget] before calling this to decide whether its own confirmation
     * shows `app_lock_second_remove_fingerprint` — a static read, not something this method
     * needs to report back.
     */
    fun removeSecondPin(currentRealPin: String) {
        act(currentRealPin, realOnly = true) {
            container.appLock.removeDecoy()
            refresh()
        }
    }

    /**
     * "Unlock with fingerprint" turned ON — [target] is [AppLockSlot.Real] from the real
     * session, [AppLockSlot.Decoy] from the decoy session; the screen never offers a choice
     * here. Runs the one successful fingerprint prompt
     * [chat.skein.data.AppLockRepository.enableFingerprint] wraps, behind this page's own
     * re-authentication. The target is decided by the session open now, whatever the caller
     * passed, so a decoy page can never hand a finger the real chats.
     */
    fun enableFingerprint(currentPin: String, target: AppLockSlot) {
        act(currentPin) {
            val forSession = if (decoyNow()) AppLockSlot.Decoy else target
            // A `false` here is the system prompt itself being dismissed, timing out, or a
            // Keystore failure — not a wrong PIN (that was just checked by `act`), so there is
            // no error line: the row simply stays off, [AndroidDeviceAuth]'s own Cancelled
            // shape for a biometric flow the owner backed out of.
            if (container.appLock.enableFingerprint(forSession)) refresh() else _ui.update { it.copy(busy = false) }
        }
    }

    /** "Unlock with fingerprint" turned off — both sessions. */
    fun disableFingerprint(currentPin: String) {
        act(currentPin) {
            container.appLock.disableFingerprint()
            refresh()
        }
    }

    /**
     * "Fingerprint opens" — real session only, shown while fingerprint unlock is on AND a
     * second PIN exists.
     */
    fun setFingerprintTarget(currentRealPin: String, target: AppLockSlot) {
        act(currentRealPin, realOnly = true) {
            container.appLock.setFingerprintTarget(target)
            refresh()
        }
    }

    /**
     * "Turn off app lock" — real session only; there is no way to turn off a lock from inside
     * the decoy it is hiding.
     */
    fun turnOffLock(currentPin: String) {
        act(currentPin, realOnly = true) {
            container.appLock.turnOff()
            container.turnedOffFromSettings()
            refresh()
        }
    }

    /**
     * Every mutating control on this page shares this shape: re-authenticate against the
     * CALLING session's own slot — [chat.skein.data.AppLockRepository.verify]'s `expectedSlot`,
     * which is what makes a decoy session's re-auth refuse the real PIN as an ordinary wrong
     * entry (no oracle) — and only on a match run [body].
     */
    private fun act(currentPin: String, realOnly: Boolean = false, body: suspend () -> Unit) {
        val lock = container.lockState.value
        if (lock == LockState.Locked) return
        if (realOnly && lock == LockState.Decoy) return
        _ui.update { it.copy(busy = true, error = null, lockedOutMillis = null, lockedOutUntil = null, notice = null, done = null) }
        viewModelScope.launch {
            val slot = if (lock == LockState.Decoy) AppLockSlot.Decoy else AppLockSlot.Real
            when (val result = container.appLock.verify(currentPin, slot)) {
                // The session that authorised the change must still be the one open: a relock
                // that landed during the re-authentication drops it, rather than letting a
                // turn-off or a new PIN act under the lock screen.
                is AppLockVerifyResult.Matched -> if (container.lockState.value == lock) body() else refresh()

                AppLockVerifyResult.Wrong -> fail(Res.string.app_lock_wrong)

                is AppLockVerifyResult.LockedOut -> lockedOut(result.remainingMillis)
            }
        }
    }

    private suspend fun applyChangeResult(result: AppLockChangeResult, onSuccess: suspend () -> Unit) {
        when (result) {
            AppLockChangeResult.Success -> onSuccess()
            AppLockChangeResult.Collision -> fail(Res.string.app_lock_must_differ)
            AppLockChangeResult.CurrentWrong -> fail(Res.string.app_lock_wrong)
            AppLockChangeResult.NotArmed -> fail(Res.string.app_lock_wrong)
            is AppLockChangeResult.LockedOut -> lockedOut(result.remainingMillis)
        }
    }

    private fun lockedOut(remainingMillis: Long) {
        val until = container.platform.monotonicClock.elapsedRealtimeMillis() + remainingMillis
        _ui.update { it.copy(busy = false, lockedOutMillis = remainingMillis, lockedOutUntil = until) }
    }

    /**
     * A refusal, and — when this wrong entry was the one that started a lockout — that
     * lockout, shown now, read the same way whichever PIN exists.
     */
    private suspend fun fail(message: StringResource) {
        val lockout = container.appLock.lockoutRemainingMillis()
        _ui.update {
            it.copy(
                busy = false,
                error = message,
                lockedOutMillis = lockout,
                lockedOutUntil = lockout?.let { container.platform.monotonicClock.elapsedRealtimeMillis() + it },
            )
        }
    }
}

/**
 * The linking screen's state.
 *
 * [pending] is the only field that matters to read twice: it is a code that has been scanned or
 * typed and is waiting for a deliberate confirm. Its presence is what draws the confirmation,
 * and clearing it is what "no" means — so back, dismissal and a timeout all reduce to the same
 * one-line assignment rather than to three code paths.
 */
data class LinkDeviceUi(
    /** What the user has typed so far, normalised for display as they type. */
    val typed: String = "",
    /** A code awaiting the deliberate act. Non-null means the confirmation is up. */
    val pending: String? = null,
    val busy: Boolean = false,
    /** The one refusal. Never which of the six. */
    val refused: Boolean = false,
    /**
     * The server was not reached at all — not a refusal, and not a statement about any code.
     */
    val unreachable: Boolean = false,
    /**
     * True once a pairing has been confirmed, so the screen can hand back to the device list.
     */
    val linked: Boolean = false,
    /**
     * A handle a SCANNED PROFILE QR named, or null.
     *
     * The screen leaves for the preview when this appears — [linked]'s one-shot shape exactly,
     * and set on the one path that can produce it. Note where it does NOT appear: [pending]
     * still holds only pairing codes, and nothing in this class can turn one into the other.
     */
    val scannedUsername: String? = null,
)

/**
 * Scanning, typing, and the confirmation between either of them and the server.
 *
 * [scan] and [submitTyped] differ in where the string came from and in nothing else: both end
 * at [LinkDeviceUi.pending], and only [confirm] talks to the server.
 */
class LinkDeviceViewModel(private val container: AppContainer) : ViewModel() {
    private val _ui = MutableStateFlow(LinkDeviceUi())
    val ui: StateFlow<LinkDeviceUi> = _ui.asStateFlow()

    /** Typed entry, normalised as it is typed so the field shows what will be sent. */
    fun setTyped(raw: String) {
        _ui.value = _ui.value.copy(typed = typeablePairingCode(raw), refused = false, unreachable = false)
    }

    /** The typed code reaches the confirmation — and only the confirmation. */
    fun submitTyped() {
        offer(_ui.value.typed)
    }

    /**
     * The scanner. Cancelling, failing and having no scanner are the same answer (see
     * [chat.skein.platform.CodeScanner]) and none of them is an error worth showing: the user
     * dismissed a camera and is looking at the field they can type into instead.
     */
    fun scan() {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(refused = false, unreachable = false)
            val scanned = runCatching { container.platform.codeScanner.scan() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
                ?: return@launch
            /*
             * One branch, and it is a classification rather than a second flow. A camera
             * pointed at a code produces one string and this product now prints two kinds;
             * deciding which is `ProfileLinks`' job, once, for the scanner and the deep-link
             * resolver alike.
             *
             * The order matters and is the safe one: only a string that says it is a LINK can
             * be a profile, so a pairing code — which satisfies the username expression on its
             * own — falls through to `offer` exactly as it always has. Nothing about the
             * pairing path changed, including its refusal of anything that is not code-shaped.
             */
            val username = ProfileLinks.usernameFromLink(scanned)
            if (username != null) {
                _ui.value = _ui.value.copy(scannedUsername = username)
            } else {
                offer(scanned)
            }
        }
    }

    /** Back, dismissal, and a timeout are all this. */
    fun cancel() {
        _ui.value = _ui.value.copy(pending = null)
    }

    /** The deliberate act, and the only method here that reaches the network. */
    fun confirm() {
        val code = _ui.value.pending ?: return
        _ui.value = _ui.value.copy(busy = true, refused = false, unreachable = false)
        viewModelScope.launch {
            runCatching { container.api.confirmDeviceLink(code) }
                .onSuccess { _ui.value = _ui.value.copy(busy = false, pending = null, typed = "", linked = true) }
                .onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    // The split is between "the server refused" and "there was no server", and
                    // it is the only split. Which refusal is deliberately unknowable — a
                    // transport failure says nothing about any code, so reporting it is not a
                    // disclosure; a 4xx says nothing more than "no".
                    _ui.value = _ui.value.copy(
                        busy = false,
                        pending = null,
                        refused = failure is SkeinApiException,
                        unreachable = failure !is SkeinApiException,
                    )
                }
        }
    }

    /**
     * One door for both entries. A payload that is not code-shaped is refused exactly as the
     * server's six causes are, and never explained.
     */
    private fun offer(raw: String) {
        val code = normalisePairingCode(raw)
        _ui.value = if (code == null) {
            _ui.value.copy(pending = null, refused = true, unreachable = false)
        } else {
            _ui.value.copy(pending = code, refused = false, unreachable = false)
        }
    }
}

/**
 * What survives typing: the code alphabet, plus the separator a printed code may carry.
 *
 * Bounded generously rather than exactly, because the server owns the length and the alphabet
 * and a client that hard-codes its guess is a client that starts refusing valid codes the day
 * the server picks a different one. This is the shape check that keeps a URL, a vCard and a 4
 * KB blob out of the confirmation; the server remains the authority on whether a code-shaped
 * string is a code.
 */
private fun typeablePairingCode(raw: String): String = raw
    .uppercase()
    .filter { it in 'A'..'Z' || it in '0'..'9' || it == '-' }
    .take(PAIRING_CODE_TYPED_MAX)

/**
 * The scanned or typed string reduced to the code the server will be asked about, or null if it
 * cannot be one.
 */
private fun normalisePairingCode(raw: String): String? {
    val cleaned = raw.trim().uppercase().filterNot { it == '-' || it.isWhitespace() }
    if (cleaned.length !in PAIRING_CODE_MIN..PAIRING_CODE_MAX) return null
    if (!cleaned.all { it in 'A'..'Z' || it in '0'..'9' }) return null
    return cleaned
}

private const val PAIRING_CODE_MIN = 4
private const val PAIRING_CODE_MAX = 16
private const val PAIRING_CODE_TYPED_MAX = PAIRING_CODE_MAX + 4
