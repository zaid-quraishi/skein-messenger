package chat.skein

import app.cash.sqldelight.db.SqlDriver
import chat.skein.data.AppLockRepository
import chat.skein.data.AppLockSlot
import chat.skein.data.AppLockVerifyResult
import chat.skein.data.AttachmentRepository
import chat.skein.data.BlockRepository
import chat.skein.data.ChatLockRepository
import chat.skein.data.ConversationRepository
import chat.skein.data.DeviceRepository
import chat.skein.data.LocalStore
import chat.skein.data.MediaProgress
import chat.skein.data.MessageRepository
import chat.skein.data.ReactionRepository
import chat.skein.data.SearchRepository
import chat.skein.data.SessionStore
import chat.skein.data.StarRepository
import chat.skein.data.StickerRepository
import chat.skein.data.StoryRepository
import chat.skein.data.TransactionRunner
import chat.skein.data.UserRepository
import chat.skein.db.SkeinDb
import chat.skein.debug.HaltPoints
import chat.skein.media.MediaStaging
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinEndpoints
import chat.skein.net.SkeinSocket
import chat.skein.net.SocketEvent
import chat.skein.net.SocketState
import chat.skein.net.buildHttpClient
import chat.skein.outbox.OutboxEvent
import chat.skein.outbox.OutboxRepository
import chat.skein.outbox.Sender
import chat.skein.platform.NetworkStatus
import chat.skein.platform.Notifier
import chat.skein.platform.Platform
import chat.skein.sync.EventApplier
import chat.skein.sync.SyncEngine
import chat.skein.sync.SyncReason
import chat.skein.sync.TypingBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Manual constructor injection. No Koin, no Hilt.
 *
 * Every field is `by lazy` and the laziness is load-bearing: `Application.onCreate` must
 * perform zero I/O, so constructing this object must not open the database, read a preference,
 * or touch disk.
 */
class AppContainer(val platform: Platform, val endpoints: SkeinEndpoints = SkeinEndpoints()) {
    /** Application-scoped, supervised: one failing child never takes the others down. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * WAL permits exactly one writer. Serialising in Kotlin deletes the entire
     * retry-on-`SQLITE_BUSY` code path.
     */
    val writeDispatcher = Dispatchers.IO.limitedParallelism(1)

    /**
     * Assigned by `:androidApp` immediately after construction — it needs a `Context`, and the
     * notifier needs the container, so the cycle is broken here rather than with a factory
     * lambda. Setting it costs no I/O.
     */
    var notifier: Notifier = Notifier.NoOp

    private val driver: SqlDriver by lazy { platform.sqlDriver() }

    val db: SkeinDb by lazy { SkeinDb(driver) }

    val write: TransactionRunner by lazy { TransactionRunner(db, writeDispatcher) }

    /**
     * The account's copy of itself on this handset, and the one thing that removes it. Held by
     * the container rather than reached through a repository because two unrelated events end
     * an account's ownership of the store and both live in [session].
     */
    val local: LocalStore by lazy { LocalStore(db, write, platform.media) }

    /**
     * `quiesce` is `sender.stop()` and is reached through a lambda because the dependency runs
     * the other way — [Sender] takes a [SessionStore], so [SessionStore] cannot take a
     * [Sender]. Evaluated at call time, which is what lets a `by lazy` declared BELOW this
     * line be the thing it calls: the first session to end is long after `boot()` built both.
     */
    val session: SessionStore by lazy {
        SessionStore(
            db,
            write,
            local,
            quiesce = { sender.stop() },
            onSessionEnded = {
                platform.appLockBiometric.disable()
                platform.appLockMarker.remove()
                _lockState.value = LockState.Off
            },
        )
    }

    /**
     * The app lock's storage, hashing and lockout — everything about PIN policy that does not
     * touch routing, the spine, or notifications.
     */
    val appLock: AppLockRepository by lazy {
        AppLockRepository(session, platform.appLockHasher, platform.appLockBiometric, platform.monotonicClock, platform.appLockMarker)
    }

    val http by lazy {
        buildHttpClient(
            platform.httpEngine(),
            session,
            isDecoy = { lockState.value == LockState.Decoy },
            ownAvatarUrl = {
                session.peek()?.userId?.let { me -> write.write { db.userQueries.byId(me).executeAsOneOrNull()?.avatar_url } }
            },
            apiBaseUrl = endpoints.baseUrl,
        )
    }

    val api: SkeinApi by lazy { SkeinApi(http, endpoints) }

    val outbox: OutboxRepository by lazy { OutboxRepository(db, write, platform.clock) }

    val messages: MessageRepository by lazy {
        MessageRepository(db, write, session, api, platform.clock, platform.outboxScheduler) { sender.wake() }
    }

    /**
     * The private star and the Starred screen — [messages]' sibling, never its section: a
     * per-user mark no other participant may see, with a table and a screen of its own.
     */
    val starred: StarRepository by lazy {
        StarRepository(db, write, api, platform.clock, platform.outboxScheduler, chatLock.locked, decoy) { sender.wake() }
    }

    val conversations: ConversationRepository by lazy {
        ConversationRepository(
            db,
            write,
            platform.clock,
            platform.outboxScheduler,
            chatLock.locked,
            decoy,
        ) { sender.wake() }
    }

    val mediaProgress: MediaProgress by lazy { MediaProgress() }

    val attachments: AttachmentRepository by lazy { AttachmentRepository(db, write, api, platform.media, held = { staging.heldPaths() }) }

    /** The sticker catalog's mirror and byte cache. */
    val stickers: StickerRepository by lazy { StickerRepository(db, write, api, platform.media) }

    val stories: StoryRepository by lazy { StoryRepository(api, platform.media, isDecoy = { lockState.value == LockState.Decoy }) }

    val reactions: ReactionRepository by lazy { ReactionRepository(db, write, session) }

    /**
     * pick → compress → thumbnail → BlurHash → [chat.skein.data.StagedMedia]. The composer's
     * only route to the capture seam, so no screen holds a [chat.skein.platform.MediaPlatform]
     * of its own.
     */
    val staging: MediaStaging by lazy { MediaStaging(platform.media) }

    /**
     * Parse, the local FTS index, the server call and the hybrid merge. Reads only: it
     * enqueues nothing, so nothing here can wake [sender] or touch the outbox.
     */
    // The locked set reaches search for the same reason it reaches the conversation
    // repository, and more urgently: search's SERVER half returns bodies this device may not
    // even hold, so nothing but a filter here can keep a locked chat unfindable.
    val search: SearchRepository by lazy {
        SearchRepository(db, write, api, session, chatLock.locked, decoy, isDecoy = { lockState.value == LockState.Decoy })
    }

    val devices: DeviceRepository by lazy {
        DeviceRepository(
            api,
            session,
            isDecoy = { lockState.value == LockState.Decoy },
            deviceName = { platform.deviceName },
            nowMillis = { platform.clock.nowMillis() },
        )
    }

    val users: UserRepository by lazy { UserRepository(db, write, api) }

    val blocks: BlockRepository by lazy { BlockRepository(db, write, api, decoy) }

    /**
     * Chat lock: the locked set for this handset, and the device-authentication gate in front
     * of it. No API dependency, because nothing about a lock ever reaches the server.
     */
    val chatLock: ChatLockRepository by lazy { ChatLockRepository(session, platform.deviceAuth) }

    val typing: TypingBus by lazy { TypingBus() }

    val callBus: chat.skein.call.CallBus by lazy { chat.skein.call.CallBus() }

    val callController: chat.skein.call.CallController by lazy {
        chat.skein.call.CallController(
            scope = appScope,
            api = api,
            bus = callBus,
            media = platform.callMedia,
            clock = platform.clock,
            me = { session.peek()?.userId },
            ensureMedia = { video ->
                platform.media.ensureAudioPermission() &&
                    (!video || platform.media.ensureCameraPermission())
            },
            relayOnly = { session.get(chat.skein.data.SyncKeys.FORCE_RELAY_CALLS) == "1" },
            locked = { lockState.value == LockState.Locked || lockState.value == LockState.Decoy },
        ).also { it.start() }
    }

    /**
     * One conversation off the device as a file the user controls. It talks to the store and
     * to the media seam and to nothing else — an export issues no request, which is why there
     * is no `api` here and why it works with the radio off.
     */
    val exporter: chat.skein.export.ChatExporter by lazy {
        chat.skein.export.ChatExporter(db, write, platform.media, platform.clock)
    }

    val sender: Sender by lazy {
        Sender(
            scope = appScope,
            db = db,
            write = write,
            outbox = outbox,
            messages = messages,
            reactions = reactions,
            api = api,
            session = session,
            clock = platform.clock,
            scheduler = platform.outboxScheduler,
            media = platform.media,
            progress = mediaProgress,
            onUnauthenticated = { _route.value = Route.Auth },
            // The ack path's gap heal (Sender's docblock): same target the socket applier's
            // `syncConversation` uses, so both loss detectors converge on the one catch-up
            // path.
            onSeqGap = { cid -> syncEngine.syncConversation(cid) },
            // The natural accept: the same call `ConversationViewModel.acceptRequest()` makes,
            // so the button gesture and the reply gesture converge on one authority for
            // `conversation.request`. The cid is ignored because the delta is not per
            // conversation — one pull carries every row whose `updated_at` moved, and the
            // accept bumped exactly that.
            onAccepted = { _ -> syncEngine.refreshConversations() },
        )
    }

    val syncEngine: SyncEngine by lazy {
        // `{ notifier }` for the reason the applier below takes it the same way: the notifier
        // is assigned after construction, so an instance captured here would be `NoOp`
        // forever.
        SyncEngine(
            db, write, api, conversations, messages, session, platform.clock,
            notifier = { notifier },
            onUnauthenticated = { _route.value = Route.Auth },
            scope = appScope,
        )
    }

    val socket: SkeinSocket by lazy {
        SkeinSocket(
            appScope,
            http,
            api,
            endpoints,
            session,
            platform.clock,
            onUnauthenticated = { _route.value = Route.Auth },
        )
    }

    val applier: EventApplier by lazy {
        EventApplier(
            db = db,
            write = write,
            messages = messages,
            session = session,
            typing = typing,
            calls = callBus,
            clock = platform.clock,
            syncConversation = { cid -> syncEngine.syncConversation(cid) },
            syncMetadata = { syncEngine.refreshConversations() },
            advanceDelivered = { cid -> syncEngine.advanceDelivered(cid) },
            onSessionCleared = { _route.value = Route.Auth },
            notifier = { notifier },
            hooks = EventApplier.SyncHooks(
                requestMetadataRefresh = { syncEngine.requestMetadataRefresh() },
                refreshRoster = { cid -> syncEngine.refreshRoster(cid) },
                clearIfRead = { cid -> syncEngine.clearIfRead(cid) },
            ),
        )
    }

    private val _route = MutableStateFlow<Route>(Route.Loading)

    /** Where the app should be. A `401` from anywhere lands on [Route.Auth]. */
    val route: StateFlow<Route> = _route.asStateFlow()

    fun routeTo(route: Route) {
        _route.value = route
    }

    /**
     * `Off | Locked | Real | Decoy` — in-memory only, never persisted beyond the secrets
     * [appLock] itself keeps. Starts [LockState.Off]; nothing acts on it before [boot] has
     * decided, because [onForegrounded] leaves the network alone while [route] is still
     * [Route.Loading] and [chatListOrGate] only ever tests `!= Real`.
     */
    private val _lockState = MutableStateFlow(LockState.Off)
    val lockState: StateFlow<LockState> = _lockState.asStateFlow()

    /**
     * The producer backstop: `true` exactly while [lockState] is [LockState.Decoy]. A dumb,
     * derived [Flow] rather than a value each mutation site has to remember to also set —
     * [ConversationRepository], [SearchRepository] and [StarRepository] all take it the same
     * way they already take `chatLock.locked`, so a list producer emits empty under decoy
     * without knowing anything about routing or the PIN.
     */
    val decoy: Flow<Boolean> = lockState.map { it == LockState.Decoy }

    /** The emoji panel's recent GIFs and stickers, list producers under the lock. */
    val panelRecents: chat.skein.data.PanelRecents by lazy {
        chat.skein.data.PanelRecents(db, chatLock.locked, decoy) { session.peek()?.userId }
    }

    /**
     * What the sync thread and the connection title show, one flow for the chat list and the
     * conversation both. Lazy, so building the container starts no socket, and shared only
     * while a screen watches it.
     */
    val threadState: StateFlow<chat.skein.ui.ThreadState> by lazy {
        combine(socket.state, platform.networkStatus, decoy) { socket, net, isDecoy -> chat.skein.ui.threadStateOf(socket, net, isDecoy) }
            .stateIn(appScope, SharingStarted.WhileSubscribed(THREAD_STATE_STOP_MS), chat.skein.ui.ThreadState.Weaving)
    }

    private fun spineAllowed(): Boolean = _lockState.value == LockState.Off || _lockState.value == LockState.Real

    /**
     * The reader is present: the app is in the foreground AND an unlocked session is showing.
     * `foregrounded` alone flips true the moment somebody opens the app to the lock screen, so
     * a conversation composed under the overlay would mark the away-window's messages read and
     * tell the peer, with nobody unlocked. A cold flow, like [decoy], so constructing the
     * container starts nothing — and a getter, because [foregrounded] is declared further down
     * this class and is not yet initialised here.
     */
    val present: Flow<Boolean>
        get() = combine(foregrounded, lockState) { fg, lock -> fg && (lock == LockState.Off || lock == LockState.Real) }

    /** [present], read once, for the reader actions that decide synchronously. */
    fun isPresent(): Boolean = _foregrounded.value && spineAllowed()

    /**
     * The handset's chosen relock timeout, cached in memory. Refreshed on every unlock — see
     * [refreshRelockTimeoutCache] — which is the only time it can have changed underneath a
     * running process, since the Settings row that writes it is reachable only from an unlocked
     * session.
     */
    @Volatile
    private var cachedRelockTimeoutMillis: Long = 0L

    /**
     * `internal` rather than `private` so the App lock page's own "Lock the app" row can
     * re-read the cache the instant the owner changes it, without waiting for the next unlock
     * this class's other callers rely on.
     */
    internal suspend fun refreshRelockTimeoutCache() {
        cachedRelockTimeoutMillis = appLock.relockTimeoutMillis()
    }

    /**
     * When the app last left the foreground while unlocked, on the monotonic clock — `null`
     * when not currently away.
     */
    private var backgroundedAtElapsedMillis: Long? = null

    private var excursionAwayAtElapsedMillis: Long? = null

    /**
     * Set around a trusted excursion: a picker, the scanner, a share sheet, `ACTION_VIEW`, the
     * Play update flow, a notification-settings screen, chat-lock's own `DeviceAuth` prompt,
     * or the App lock page's fingerprint-enable prompt. An `ON_STOP` raised while this is true
     * does not arm the relock — see [beginTrustedExcursion].
     */
    @Volatile
    internal var internalActivityInFlight: Boolean = false
        private set

    private var excursionBoundJob: Job? = null

    init {
        // Sets two lambdas and nothing else — no I/O, the construction rule above.
        platform.excursions?.attach(begin = ::beginTrustedExcursion, end = ::endTrustedExcursion)
    }

    /**
     * Call immediately before launching a trusted excursion. The launch points live in
     * `:androidApp` and reach this through [chat.skein.platform.TrustedExcursions], which this
     * container registers itself with at construction.
     */
    fun beginTrustedExcursion() {
        internalActivityInFlight = true
        excursionBoundJob?.cancel()
        // The excursion is BOUNDED: even a trusted one cannot hold the lock open past 5
        // minutes away. On return, [onForegrounded] applies the same bound on the monotonic
        // clock; this covers an app that never comes back.
        excursionBoundJob = appScope.launch {
            kotlinx.coroutines.delay(EXCURSION_BOUND_MS)
            if (internalActivityInFlight && !_foregrounded.value) {
                internalActivityInFlight = false
                leftTheApp()
                relock()
            }
        }
    }

    /**
     * Call when the excursion's result arrives, whether or not the app is still foregrounded. A
     * fire-and-forget launch (a share sheet, `ACTION_VIEW`) has no result; for those the return
     * to the foreground ends it ([onForegrounded]).
     *
     * A [returning] result arriving while the app is away: Android 7 to 10 prove a credential
     * in an Activity of the system's, which delivers the answer and only then finishes and
     * resumes this app. It does not end the Locked chats visit the PIN has just opened: no
     * departure is counted.
     */
    fun endTrustedExcursion(returning: Boolean = false) {
        if (!internalActivityInFlight) return
        internalActivityInFlight = false
        excursionBoundJob?.cancel()
        excursionBoundJob = null
        val away = excursionAwayAtElapsedMillis
        excursionAwayAtElapsedMillis = null
        // The flag clears and, for Immediately, the relock happens right now rather than
        // waiting for whatever ON_START eventually follows.
        if (!_foregrounded.value) {
            if (!returning) leftTheApp()
            departedNow(relockNow = !returning, since = away)
        }
    }

    /**
     * The app is away from [since] (now, unless it left earlier), with an unlocked session
     * open: start the relock timer, and under Immediately (the default) relock at once, or,
     * with [relockNow] false, at the return ([onForegrounded] measures from [since]).
     */
    private fun departedNow(relockNow: Boolean = true, since: Long? = null) {
        if (_lockState.value != LockState.Real && _lockState.value != LockState.Decoy) return
        backgroundedAtElapsedMillis = since ?: platform.monotonicClock.elapsedRealtimeMillis()
        if (relockNow && cachedRelockTimeoutMillis == 0L) relock()
    }

    /**
     * The one function every route-to-ChatList transition consults: `boot()`,
     * `AuthViewModel.verify`, `completeProfile`. Returns [Route.Locked], and drops [lockState]
     * to [LockState.Locked], when a real PIN exists and the in-memory state is not already
     * [LockState.Real] — otherwise [Route.ChatList]. With no PIN set this returns exactly
     * [Route.ChatList], so sign-up and sign-in are byte-for-byte unchanged.
     */
    suspend fun chatListOrGate(): Route {
        if (appLock.isArmed()) {
            if (_lockState.value == LockState.Real) return Route.ChatList
            _lockState.value = LockState.Locked
            return Route.Locked
        }
        if (_lockState.value != LockState.Off) _lockState.value = LockState.Off
        return Route.ChatList
    }

    /**
     * The lock screen's PIN field. A suspend function, not fire-and-forget, so the caller gets
     * [AppLockVerifyResult.Wrong]/[AppLockVerifyResult.LockedOut] back for its own UI state —
     * but the actual entry into a session, on a match, is dispatched onto [appScope] exactly as
     * `AuthViewModel.verify`'s own `boot()` call is: the route change this triggers can tear
     * down whatever scope called `unlock()`, and the entry must survive that.
     */
    suspend fun unlock(entered: String): AppLockVerifyResult {
        // Backstop: a lock screen with no PIN behind it can never be opened by one.
        if (!appLock.isArmed()) {
            settleIfUnarmed()
            return AppLockVerifyResult.Wrong
        }
        val result = appLock.verify(entered)
        if (result is AppLockVerifyResult.Matched) {
            // A PIN match closes any fingerprint prompt still open on the lock screen.
            platform.appLockBiometric.cancel()
            appScope.launch { enterUnlocked(result.slot) }
        }
        return result
    }

    /** Serialises [enterUnlocked]'s claim, so "acts only from Locked" is one atomic step. */
    private val unlockGate = Mutex()

    /**
     * A PIN match and a fingerprint match both end here — never anywhere else. Acts only from
     * [LockState.Locked], so a fingerprint result that arrives after a PIN already opened a
     * session (or after a relock race) does nothing.
     *
     * The claim is atomic: the check and the state change sit under [unlockGate], across the
     * store writes between them, so a PIN match and a finger landing together — or a double
     * submit — open exactly one session.
     */
    internal suspend fun enterUnlocked(slot: AppLockSlot) {
        val claimed = unlockGate.withLock {
            if (_lockState.value != LockState.Locked || session.peek() == null) return@withLock false
            // al_quiet's bookkeeping first, before anything else this function does.
            appLock.enter(slot)
            refreshRelockTimeoutCache()
            when (slot) {
                AppLockSlot.Decoy -> {
                    notifier.clearAll()
                    // The relock quiesce, run here too rather than assumed: a Locked reached
                    // by a cold boot never ran relock(), and whatever started a socket or
                    // filled the stories snapshot meanwhile must not carry into the decoy.
                    socket.disconnect()
                    sender.stop()
                    stories.forget()
                    // The policy notice is the account's too, held only in memory: a decoy
                    // that never synced has none. The real session's next delta brings it
                    // back.
                    syncEngine.forgetPolicyNotice()
                    // A fresh session id: this decoy never inherits the last one's stack. The
                    // route before the state, in both arms: whoever sees the new state sees
                    // its route too, and the frame between is covered (`lockCoverShown`:
                    // Locked over a session route).
                    _route.value = Route.Decoy(kotlin.uuid.Uuid.random().toString())
                    _lockState.value = LockState.Decoy
                }

                AppLockSlot.Real -> {
                    _route.value = Route.ChatList
                    _lockState.value = LockState.Real
                }
            }
            true
        }
        if (!claimed) return
        // An unlock that completes with the app already in the background is a departure from
        // this moment — never a session left open for the next ON_START.
        if (!_foregrounded.value) departedNow()
        if (slot == AppLockSlot.Real) resumeSpine()
    }

    /**
     * Backgrounded past the relock timeout, not during a trusted excursion or a call.
     *
     * The state becomes [LockState.Locked] first, then the quiesce — `socket.disconnect()`,
     * `stories.forget()`, every prompt from the unlocked session cancelled. In that order so a
     * [resumeSpine] still running from the unlock this relock interrupts sees `Locked` before
     * or after its own connect and undoes it; and the call controller, which reads the state,
     * ignores any offer from that instant.
     */
    internal fun relock() {
        val from = _lockState.value
        if (from != LockState.Real && from != LockState.Decoy) return
        if (callActive()) return
        _lockState.value = LockState.Locked
        socket.disconnect()
        if (from == LockState.Decoy) sender.start()
        stories.forget()
        platform.appLockBiometric.cancel()
        chatLock.cancelPrompt()
        _route.value = Route.Locked
    }

    /**
     * "Forgot PIN?" on the lock screen: the ordinary sign-out — this device's revoke, admitted
     * while Locked, then [SessionStore.endSession]'s wipe, which takes every lock key, the
     * fingerprint key and the marker — and the sign-in screen. Identical whether or not a
     * second PIN or a fingerprint is set.
     */
    suspend fun forgotPin() {
        if (_lockState.value != LockState.Locked) return
        devices.signOut()
        _route.value = Route.Auth
    }

    /**
     * "Arming the lock inside a running session sets `Real`, because the owner is already in".
     * Called by the App lock page's own "Turn on" immediately after [AppLockRepository.set]
     * succeeds. The owner just typed the PIN twice in an already-open session, so nothing here
     * asks for it a third time — this only makes [lockState] agree with what
     * [AppLockRepository.isArmed] now says, so a relock from this point on gates on it. Also
     * seeds [cachedRelockTimeoutMillis] from the handset's own persisted choice.
     */
    suspend fun armedFromSettings() {
        // Only from Off: arming never overrides a relock or a session that moved.
        if (_lockState.value != LockState.Off) return
        refreshRelockTimeoutCache()
        _lockState.value = LockState.Real
        // Armed with the app already in the background (Home during "Turn on"): a departure
        // from this moment, so Immediately locks now rather than leaving it open to the next
        // ON_START.
        if (!_foregrounded.value) departedNow()
    }

    /**
     * [set]'s complement, called by the App lock page's own "Turn off app lock" after
     * [AppLockRepository.turnOff] succeeds.
     *
     * Only from `Real`.
     */
    suspend fun turnedOffFromSettings() {
        when (_lockState.value) {
            LockState.Real -> _lockState.value = LockState.Off
            LockState.Locked -> settleIfUnarmed()
            LockState.Off, LockState.Decoy -> Unit
        }
    }

    /** A lock screen over no lock at all opens the app, as [chatListOrGate] would. */
    private suspend fun settleIfUnarmed() {
        if (_lockState.value != LockState.Locked || appLock.isArmed() || session.peek() == null) return
        _lockState.value = LockState.Off
        _route.value = Route.ChatList
        resumeSpine()
    }

    private fun callActive(): Boolean = when (callController.state.value) {
        is chat.skein.call.CallState.OutgoingRinging,
        is chat.skein.call.CallState.IncomingRinging,
        is chat.skein.call.CallState.Active,
        -> true

        else -> false
    }

    /**
     * Called once by the cold-start destination's first composition. A plain function rather
     * than something buried inside a `@Composable` body specifically so a JVM test can call it
     * directly and assert the checkpoint fired, with no Compose test rule required.
     */
    fun onRendered() {
        HaltPoints.haltIfArmed(HaltPoints.RENDERED)
    }

    /**
     * Whether a push wake may sync and post a notification — the shared, jvm-testable gate
     * [chat.skein.android.push .SkeinMessagingService]'s FCM callback and any future wake path
     * must both pass.
     *
     * A session, full stop.
     */
    suspend fun mayWake(): Boolean = session.peek() != null || session.load() != null

    /**
     * The introduction has been shown, so the sign-in field is next.
     *
     * The key is written before the route moves, and that order is the whole of what makes
     * "once per installation" true across a process death: a kill between the two costs the
     * user one more look at three screens, where the other order would record an introduction
     * nobody ever finished seeing.
     */
    fun introductionSeen() {
        appScope.launch {
            runCatching { session.put(chat.skein.data.SyncKeys.WELCOME_SEEN_VERSION, INTRODUCTION_VERSION) }
                .onFailure { if (it is CancellationException) throw it }
            _route.value = Route.Auth
        }
    }

    /**
     * Runs on the IO dispatcher and is not awaited by `Application.onCreate`, in exactly this
     * order.
     */
    suspend fun boot() {
        // (a) session — routing to Auth and returning if absent, before any network call.
        val current = session.load()
        if (current == null) {
            // (a₀) …or to the introduction, when this INSTALLATION has not been shown the
            // current one. Keyed on the device rather than on an account: whoever is holding a
            // phone that has already introduced itself gets the sign-in field, and a sign-out
            // does not bring three screens back.
            val seen = session.get(chat.skein.data.SyncKeys.WELCOME_SEEN_VERSION)
            _route.value = if (seen == INTRODUCTION_VERSION) Route.Auth else Route.Welcome
            return
        }

        armSessionEndForgets()

        // (a′′) the app lock gate — before anything else a session unlocks: with no PIN armed
        // this returns Route.ChatList exactly as before, so sign-up and sign-in are
        // byte-for-byte unchanged.
        if (chatListOrGate() == Route.Locked) {
            _route.value = Route.Locked
            return
        }

        _route.value = Route.ChatList
        resumeSpine()
    }

    /** Whether this process's first spine has swept `filesDir/outbox`. */
    private val stagedSweepRan = MutableStateFlow(false)

    /**
     * Today's boot tail, lifted out so a real unlock following a relock — [enterUnlocked]'s
     * [chat.skein.data.AppLockSlot.Real] arm — can run it again in the same process without
     * [boot]'s session/gate checks, which a second `unlock()` must not repeat.
     * [observeTriggers] is idempotent on its own, so calling this twice in one process is safe
     * by construction rather than by a second guard here. It runs first, before the socket that
     * feeds it.
     */
    internal suspend fun resumeSpine() {
        if (!spineAllowed()) return

        // (a⁰) the triggers first, before anything they react to. The socket's frames are
        // applied only by the collector armed here, and its event flow keeps nothing for a late
        // subscriber: armed after the connect and the cold-start sync, as it was, a receipt in
        // between was dropped (a peer's read moves only their own participant row, which no
        // delta the reader fetches carries), and a sync that hung or was cancelled left the
        // process with a connected socket and no ticks at all.
        observeTriggers()

        // (a′) the locked set, read before the first chat-list composition so a locked
        // conversation is never briefly drawn in the ordinary list. One key read; no network,
        // so it cannot fail a boot.
        chatLock.load { ids -> conversations.existingIds(ids) }

        // (b) a fresh process should try immediately. There is no in-flight state to reconcile:
        //    the single-drainer rule means "in flight" never persists.
        sender.start()
        outbox.clearBackoff()
        // Through the `Sender` rather than the repository, because the sweep carries one
        // reconciliation — an abandoned react drops its optimistic chip — and that rule has
        // exactly one owner.
        sender.expireStale()

        if (stagedSweepRan.compareAndSet(expect = false, update = true)) {
            runCatching { attachments.sweepStagedFiles() }
                .onFailure { if (it is CancellationException) throw it }
        }

        // (c) schedule or cancel, then start the in-process drain NOW.
        if (outbox.hasQueued()) {
            platform.outboxScheduler.ensureScheduled()
            sender.wake()
        } else {
            platform.outboxScheduler.cancel()
        }

        // (d) independent of the drain, which uses REST regardless.
        if (!spineAllowed()) return
        socket.connect()
        if (!spineAllowed()) {
            socket.disconnect()
            return
        }

        // (b)+(c) run before (e) deliberately: draining first gets the user's own unsent
        // message moving before a round trip is spent on other people's. Both orders are safe
        // — if the server already accepted a send whose ack was lost, the sync batch delivers
        // that message back carrying its `client_id`, and because `local_id = client_id` the
        // upsert lands on the existing pending row.
        runCatching { syncEngine.syncOnce(SyncReason.ColdStart) }
            .onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Armed by [observeTriggers]'s first call and never again.
     *
     * `boot()` — the function that calls [observeTriggers] as its last line — runs more than
     * once in one process: a sign-in follows a sign-out in the same process
     * (`AuthViewModel.verify`, `ViewModels.kt`).
     */
    @Volatile
    private var triggersArmed = false

    /**
     * The seven immediate-retry triggers and the sync triggers, merged into one place rather
     * than scattered across callbacks.
     */
    private fun observeTriggers() {
        if (triggersArmed) return
        triggersArmed = true
        armSessionEndForgets()
        observeSpineTriggers()
    }

    /** Armed by [armSessionEndForgets]'s first call and never again, like [triggersArmed]. */
    @Volatile
    private var sessionEndArmed = false

    private fun armSessionEndForgets() {
        if (sessionEndArmed) return
        sessionEndArmed = true
        appScope.launch {
            session.session.collect {
                if (it == null) {
                    _lockState.value = if (appLock.isArmed()) LockState.Locked else LockState.Off
                    chatLock.forget()
                    stories.forget()
                    // The third: the policy notice and the version this session posted. Left
                    // behind, the next account to sign in here would be shown this one's
                    // notice and post it under its own token.
                    syncEngine.forgetPolicyNotice()
                    notifier.clearAll()
                    /*
                     * And the socket stops, and stops RECONNECTING — `disconnect()` clears
                     * `wanted`, which is what the browser's `endSession()` does first of all. A
                     * connection outliving its credential is one the server will close anyway;
                     * what it must not do meanwhile is deliver frames into a store that has
                     * just been wiped.
                     */
                    socket.disconnect()
                }
            }
        }
    }

    /** The network and socket collectors — the spine's, armed only by an unlocked session. */
    private fun observeSpineTriggers() {
        appScope.launch {
            var lastValidated = 0L
            platform.networkStatus.collect { status ->
                runCatching {
                    if (status is NetworkStatus.Validated) {
                        // Validated, not merely available, or a captive portal produces a
                        // retry storm against a login page. Rate-limited to one reset per 2 s
                        // so a flapping radio cannot hot-loop.
                        val now = platform.clock.nowMillis()
                        if (now - lastValidated >= VALIDATED_DEBOUNCE_MS) {
                            lastValidated = now
                            sender.onTrigger(OutboxEvent.NetworkValidated)
                            sender.wake()
                            socket.reconnectNow()
                        }
                    }
                    if (status is NetworkStatus.Offline) socket.onNetworkLost()
                }.onFailure(::rethrowCancellation)
            }
        }

        appScope.launch {
            socket.state.collect { state ->
                runCatching {
                    if (state == SocketState.Subscribed) {
                        sender.onTrigger(OutboxEvent.SocketSubscribed)
                        sender.wake()
                        // The classic gap after any disconnect.
                        syncEngine.syncOnce(SyncReason.SocketSubscribed)
                    }
                }.onFailure(::rethrowCancellation)
            }
        }

        /* Every applier arm writes rows for the account whose socket delivered the frame. */
        appScope.launch {
            socket.events.collect { event ->
                if (session.peek() == null && event !is SocketEvent.ConnClose) return@collect
                runCatching { applier.apply(event) }.onFailure(::rethrowCancellation)
            }
        }
    }

    /** The pending background disconnect, kept so [onForegrounded] can revoke it. */
    internal var pendingBackgroundDisconnect: Job? = null

    /**
     * Whether the app sits between ON_START and ON_STOP. The conversation screen's read gate
     * keys on it: a message arriving while the app is backgrounded with a chat left open MUST
     * NOT be marked read (the reader is not present), and the flip back to true is what marks
     * it on return. Distinct from the socket grace below — presence ends at ON_STOP; only the
     * socket gets 30 s.
     */
    private val _foregrounded = MutableStateFlow(true)
    val foregrounded: StateFlow<Boolean> = _foregrounded.asStateFlow()

    /**
     * How many times the user has left the app, counting up. Unlike [foregrounded], a trusted
     * excursion is not leaving: the device's own PIN screen (Android 10's ConfirmLockPassword),
     * a picker or the scanner stops the activity without the user going anywhere. It counts
     * when the app goes to the background with none in flight, when one ends with the app still
     * away, and when one outlasts its 5-minute bound.
     */
    private val _departures = MutableStateFlow(0L)
    val departures: StateFlow<Long> = _departures.asStateFlow()

    private fun leftTheApp() {
        _departures.value += 1
    }

    private val _updateState = MutableStateFlow<chat.skein.data.UpdateState>(chat.skein.data.UpdateState.Unknown)

    /**
     * What this install should do about its own version.
     *
     * Starts [chat.skein.data.UpdateState.Unknown] and stays there until a server actually
     * answers, which is the only state that may be assumed: the app must run normally while
     * nothing has been learned. Rendered by `UpdateHost` above the whole NavHost rather than
     * as a route, for the reason the call overlay is not a route either — it has to cover a
     * settings screen, an auth screen and a media viewer alike, and the back stack has no
     * business remembering it.
     */
    val updateState: StateFlow<chat.skein.data.UpdateState> = _updateState.asStateFlow()

    suspend fun refreshUpdateState() {
        val config = runCatching { api.runtimeConfig() }.getOrNull() ?: return

        _updateState.value = chat.skein.data.AppUpdate.decide(platform.appBuild, config.update?.android)
    }

    fun onForegrounded() {
        val now = platform.monotonicClock.elapsedRealtimeMillis()
        if (internalActivityInFlight) {
            internalActivityInFlight = false
            excursionBoundJob?.cancel()
            excursionBoundJob = null
            val away = excursionAwayAtElapsedMillis
            if (away != null && now - away >= EXCURSION_BOUND_MS) {
                leftTheApp()
                relock()
            }
        } else {
            val backgroundedAt = backgroundedAtElapsedMillis
            if (backgroundedAt != null && now - backgroundedAt >= cachedRelockTimeoutMillis) relock()
        }
        backgroundedAtElapsedMillis = null
        excursionAwayAtElapsedMillis = null

        _foregrounded.value = true
        // Revoke the grace timer FIRST, synchronously: the launch below lands on another
        // dispatcher, and a timer due in the gap would kill the socket this very trigger is
        // about to rely on.
        pendingBackgroundDisconnect?.cancel()
        pendingBackgroundDisconnect = null

        if (_route.value == Route.Loading || !spineAllowed()) return
        appScope.launch {
            runCatching {
                sender.onTrigger(OutboxEvent.Foregrounded)
                sender.wake()
                if (!spineAllowed()) return@runCatching
                socket.connect()
                if (!spineAllowed()) {
                    socket.disconnect()
                    return@runCatching
                }
                val last = session.get(chat.skein.data.SyncKeys.LAST_SYNC_AT)?.toLongOrNull() ?: 0L
                if (platform.clock.nowMillis() - last > FOREGROUND_SYNC_STALENESS_MS) syncEngine.syncOnce(SyncReason.Foreground)
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    /**
     * `ON_STOP` plus a 30 s grace so an app switch or a camera round trip does not churn the
     * connection. Never hold a socket in the background.
     *
     * The grace is a revocable intent, not a fire-and-forget: [onForegrounded] cancels it, and
     * a repeated ON_STOP replaces it rather than stacking a second timer.
     */
    fun onBackgrounded() {
        _foregrounded.value = false
        pendingBackgroundDisconnect?.cancel()
        pendingBackgroundDisconnect = appScope.launch {
            runCatching {
                kotlinx.coroutines.delay(SOCKET_GRACE_MS)
                socket.disconnect()
            }.onFailure { if (it is CancellationException) throw it }
        }

        if (internalActivityInFlight) {
            excursionAwayAtElapsedMillis = platform.monotonicClock.elapsedRealtimeMillis()
            return
        }
        leftTheApp()
        departedNow() // Immediately, the default, relocks here
    }

    /** A collector swallows every failure but cancellation, which must end it. One throw site, so
     *  the collectors' own bodies stay free of them (detekt `ThrowsCount`). */
    private fun rethrowCancellation(failure: Throwable) {
        if (failure is CancellationException) throw failure
    }

    private companion object {
        const val VALIDATED_DEBOUNCE_MS = 2_000L
        const val FOREGROUND_SYNC_STALENESS_MS = 30_000L
        const val SOCKET_GRACE_MS = 30_000L

        const val EXCURSION_BOUND_MS = 5 * 60_000L

        /** How long [threadState] outlives its last watcher: a screen change, not an absence. */
        const val THREAD_STATE_STOP_MS = 5_000L
    }
}

/**
 * The current version of the three value screens, written to
 * [chat.skein.data.SyncKeys.WELCOME_SEEN_VERSION] once an installation has been shown them.
 *
 * A constant that ships with the words it names, which is `config/skein.php`'s own argument for
 * `consent_version` applied to the client half: the number identifies a specific set of three
 * screens compiled into this APK, so raising it and rewriting the screens are one edit. A value
 * a build could be configured with independently could re-introduce a product using copy it
 * does not contain, and nothing would surface that.
 */
const val INTRODUCTION_VERSION = "1"

/**
 * `Off | Locked | Real | Decoy` — in-memory only, on [AppContainer .lockState]. Process death,
 * a crash, or a relock all land on [Locked]; the next PIN or fingerprint re-derives [Real] vs
 * [Decoy]. That single fact is what keeps a stale "decoy is active" flag from ever surviving a
 * crash into the real session.
 */
enum class LockState { Off, Locked, Real, Decoy }

sealed interface Route {
    data object Loading : Route

    /**
     * The three value screens, ahead of the sign-in field.
     *
     * Reached only from [AppContainer.boot] and only when there is no session and this
     * installation's [chat.skein.data.SyncKeys.WELCOME_SEEN_VERSION] does not match
     * [INTRODUCTION_VERSION] — so it is strictly a longer road to [Auth], never a state the
     * app returns to. `AppContainer.introductionSeen()` is the one exit.
     */
    data object Welcome : Route

    data object Auth : Route

    data object ChatList : Route

    /** The topmost lock overlay — not a back-stack destination. */
    data object Locked : Route

    /** The decoy session — deliberately not [ChatList]. */
    data class Decoy(val session: String) : Route
}
