package chat.skein.ui

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import chat.skein.AppContainer
import chat.skein.LockState
import chat.skein.Route
import chat.skein.platform.TrustedExcursions
import chat.skein.resources.Res
import chat.skein.resources.privacy_policy_lang
import coil3.compose.setSingletonImageLoaderFactory
import org.jetbrains.compose.resources.stringResource

/**
 * The whole UI. `:androidApp` calls this and supplies nothing but a deep-link stream.
 *
 * Cold start is protected: the chat list paints from SQLite and there is no loading state that
 * waits on a socket, a sync, or an auth check. That is a consequence of "SQLDelight is the
 * only thing the UI reads", not a separate optimisation.
 */
@OptIn(ExperimentalComposeUiApi::class) // the common BackHandler, as AuthScreen's
@Composable
fun SkeinApp(
    container: AppContainer,
    deviceName: String,
    pushToken: String? = null,
    deepLinks: LinkInbox<String>? = null,
    /**
     * Links that tried to start device linking.
     *
     * `LinkInbox<Unit>` and not `LinkInbox<String>`, which is the whole rule in a type: the
     * code such a link carried never crosses this boundary, so nothing downstream can pre-fill
     * it, auto-advance it, or restore it from the back stack. What travels is the fact that
     * one arrived, which is all the warning needs.
     */
    codeLinks: LinkInbox<Unit>? = null,
    /**
     * Handles a link asked to show — `skein://u/{h}` or the verified
     * `https://{webHost}/app/u/{h}`.
     */
    userLinks: LinkInbox<String>? = null,
    /**
     * Invite codes a link carried — `https://{webHost}/app/join/{code}`.
     *
     * It lands in the join dialog's field with the two-step preview untouched: the group is
     * named by `GET /invites/{code}` before anything is joined, and Join is still a tap. That
     * is what makes an invite code safe to carry from a URL where a pairing code is not.
     */
    joinLinks: LinkInbox<String>? = null,
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    navController: NavHostController = rememberNavController(),
    /**
     * Back pressed while the lock covers the app: the host sends the task to the back, as a
     * lock screen's Back does. Never a pop of the stack nobody can see.
     */
    onBackWhileLocked: () -> Unit = {},
) {
    val route by container.route.collectAsState()

    /*
     * The invite code a link brought in, held here rather than inside `ChatListScreen`.
     *
     * The flow arrives at this function and the dialog lives on the chat list, so something
     * has to bridge them; a `mutableStateOf` at the graph's root is the smallest thing that
     * does. It is cleared by the screen the moment it has been put into the field, so a return
     * to the chat list later does not re-open the dialog with a code the user already
     * dismissed.
     */
    var pendingInvite by remember { mutableStateOf<String?>(null) }

    /*
     * The one [coil3.ImageLoader], installed once at the root.
     *
     * Coil's singleton rather than a CompositionLocal of our own, so `Avatar()` stays a
     * two-argument composable that no caller has to thread a loader through — there is one
     * loader in the product for the same reason there is one `Avatar()`.
     */
    setSingletonImageLoaderFactory { context -> skeinImageLoader(context, container.http) }

    /*
     * The app lock. `cover` is the one predicate: the lock screen while Locked, the blank
     * under the held splash while an armed install boots, and the lock screen again for the
     * frames an unlock spends replacing the stack. The marker is read once, with a
     * `File.exists()` and no database.
     */
    val lock by container.lockState.collectAsState()
    val transition = remember { SessionTransition() }
    val cover = rememberLockCover(container, route, lock, navController, transition)
    val foregrounded by container.foregrounded.collectAsState()
    val lockVm = viewModel { LockViewModel(container) }

    InertWhileCovered(cover)
    LaunchedEffect(lock) { if (lock == LockState.Locked || lock == LockState.Decoy) pendingInvite = null }

    SkeinTheme(fontFamily = fontFamily) {
        // Every browser open in the shared UI is a trusted excursion.
        val platformUris = LocalUriHandler.current
        val uris = remember(platformUris) { excursionUriHandler(platformUris, container.platform.excursions) }
        // No destination content is composed while covered: see [lockAwareComposable].
        CompositionLocalProvider(LocalUriHandler provides uris, LocalLockCovered provides cover) {
            Box(Modifier.imePadding()) {
                // The host is inert, not just covered: an overlay is a sibling, and the
                // NavHost beneath it stays composed — so while covered it leaves the semantics
                // tree, and TalkBack or a `uiautomator dump` reads nothing the overlay paints
                // over. The update gate is inside it too.
                Box(if (cover) Modifier.clearAndSetSemantics {} else Modifier) {
                    CallHost(container) {
                        SkeinNavHost(container, navController, transition, deviceName, pushToken, pendingInvite) { pendingInvite = it }
                    }
                    UpdateGate(container)
                }
                when {
                    !cover -> Unit
                    route is Route.Loading -> LockCover()
                    else -> AppLockOverlay(lockVm, interactive = route is Route.Locked, foregrounded = foregrounded)
                }
            }
            // Back on the lock screen never reaches the hidden stack. Composed after the
            // NavHost, so it is registered after the NavHost's own handler and runs first.
            BackHandler(enabled = cover) { onBackWhileLocked() }
        }
    }

    /*
     * A link is acted on only once a session exists, and this is the one place that rule is
     * spelled. `Route.ChatList` is set by `AppContainer.boot()` in the line after
     * `session.load()` returns a session, so it is exactly "the token is loaded and this
     * process is signed in" — the same sentence `App.tsx` writes as `if (!session || !boot)
     * return;` before it opens either pane.
     */
    val signedIn = signedIn(route, lock)

    SessionRouting(route, lock, navController, transition)
    DeepLinkRouting(deepLinks, signedIn, navController)
    CodeLinkRouting(codeLinks, signedIn, navController)
    UserLinkRouting(userLinks, signedIn, navController)
    InviteLinkRouting(joinLinks, signedIn, navController) { pendingInvite = it }
}

/**
 * The navigation graph, lifted out of [SkeinApp] whole when the lock's wiring took that
 * function past the method-length gate. Every destination is a [lockAwareComposable].
 */
@Composable
private fun SkeinNavHost(
    container: AppContainer,
    navController: NavHostController,
    transition: SessionTransition,
    deviceName: String,
    pushToken: String?,
    pendingInvite: String?,
    onPendingInvite: (String?) -> Unit,
) {
    NavHost(
        navController = navController,
        startDestination = ChatListRoute,
        enterTransition = { if (transition.isSessionRouting(targetState)) EnterTransition.None else navEnter() },
        exitTransition = { if (transition.isSessionRouting(targetState)) ExitTransition.None else navExit() },
        popEnterTransition = { if (transition.isSessionRouting(targetState)) EnterTransition.None else navPopEnter() },
        popExitTransition = { if (transition.isSessionRouting(targetState)) ExitTransition.None else navPopExit() },
    ) {
        lockAwareComposable<ChatListRoute> {
            LaunchedEffect(Unit) { container.onRendered() }
            ChatListScreen(
                vm = viewModel { ChatListViewModel(container) },
                onOpenConversation = { cid -> navController.navigate(ConversationRoute(cid)) },
                onOpenSettings = { navController.navigate(SettingsRoute) },
                onNewGroup = { navController.navigate(CreateGroupRoute) },
                onOpenSearch = { navController.navigate(SearchRoute) },
                onOpenLocked = { navController.navigate(LockedChatsRoute) },
                inviteCode = pendingInvite,
                onInviteHandled = { onPendingInvite(null) },
                onOpenRequests = { navController.navigate(RequestsRoute) },
                policyUrl = container.policyUrl(), // the notice's link
            )
        }
        searchDestination(container, navController)
        lockAwareComposable<ConversationRoute> { entry ->
            val route = entry.toRoute<ConversationRoute>()
            val cid = route.cid
            // Keyed on the jump as well as the conversation, so tapping a second result in the
            // same conversation builds a ViewModel aimed at the new target rather than reusing
            // one whose ceiling is already seeded for the old one.
            val vm = viewModel(key = "$cid/${route.jumpToSeq}/${route.jumpToServerId}") {
                ConversationViewModel(container, cid, route.jumpToSeq, route.jumpToServerId)
            }
            // `DisposableEffect`, not `LaunchedEffect`: a `LaunchedEffect` sets the foreground
            // conversation on entry and never clears it, so leaving this screen — back, a deep
            // link, the process simply navigating elsewhere — left it "on screen" forever, and
            // `AndroidNotifier.postFor` suppressed every one of that chat's notifications from
            // then on. `onDispose` is what a `LaunchedEffect` has no equivalent of, and
            // clearing back to `null` here is what makes the suppression exactly as long as the
            // conversation is composed.
            DisposableEffect(cid) {
                val token = container.notifier.enterConversation(cid)
                onDispose { container.notifier.leaveConversation(token) }
            }
            ConversationScreen(
                vm = vm,
                onBack = { navController.popBackStack() },
                onOpenMembers = { navController.navigate(MemberListRoute(cid)) },
                onViewImage = { localId -> navController.navigate(MediaViewerRoute(localId)) },
                onOpenThread = { localId -> navController.navigate(ThreadRoute(cid, localId)) },
                onOpenGallery = { navController.navigate(GalleryRoute(cid)) },
                onOpenAcknowledgements = { navController.navigate(AcknowledgementsRoute) },
            )
        }
        lockAwareComposable<ThreadRoute> { entry ->
            val route = entry.toRoute<ThreadRoute>()
            // Stacked on the conversation rather than replacing it: the thread is a view over
            // the same rows, and Back belongs on the transcript the root sits in.
            ThreadScreen(
                vm = viewModel(key = "thread-${route.rootLocalId}") {
                    ThreadViewModel(container, route.cid, route.rootLocalId)
                },
                onBack = { navController.popBackStack() },
            )
        }
        lockAwareComposable<MediaViewerRoute> { entry ->
            val localId = entry.toRoute<MediaViewerRoute>().localId
            MediaViewerScreen(
                vm = viewModel(key = "viewer-$localId") { MediaViewerViewModel(container, localId) },
                onBack = { navController.popBackStack() },
            )
        }
        galleryDestination(container, navController)
        lockAwareComposable<CreateGroupRoute> {
            CreateGroupScreen(
                vm = viewModel { CreateGroupViewModel(container) },
                onBack = { navController.popBackStack() },
                // Replace rather than stack: the create screen has done its job and Back from
                // the new conversation belongs on the chat list, not on a form that would post
                // a second group if it were submitted again.
                onCreated = { cid ->
                    navController.popBackStack(ChatListRoute, inclusive = false)
                    navController.navigate(ConversationRoute(cid))
                },
            )
        }
        lockAwareComposable<MemberListRoute> { entry ->
            val cid = entry.toRoute<MemberListRoute>().cid
            MemberListScreen(
                vm = viewModel(key = "members-$cid") { MemberListViewModel(container, cid) },
                onBack = { navController.popBackStack() },
                // Leaving pops all the way out: the conversation is about to vanish from under
                // the screen behind this one when the delta names it in `removed`.
                onLeft = { navController.popBackStack(ChatListRoute, inclusive = false) },
            )
        }
        settingsDestinations(container, navController)
        starredDestination(container, navController)
        linkDeviceDestination(container, navController)
        lockedChatsDestination(container, navController)
        userPreviewDestination(container, navController)
        requestsDestination(container, navController)
        lockAwareComposable<AuthRoute> {
            AuthScreen(viewModel { AuthViewModel(container, deviceName) }, pushToken, container.policyUrl())
        }
        firstRunDestinations(container)
        decoyDestination(container, navController)
    }
}

/**
 * Whether the lock covers the host — provided at the root of [SkeinApp], read by every
 * [lockAwareComposable].
 */
internal val LocalLockCovered = compositionLocalOf { false }

/**
 * The one way a destination joins the graph: while the lock covers the host, the destination
 * composes nothing.
 */
internal inline fun <reified T : Any> NavGraphBuilder.lockAwareComposable(
    noinline content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit,
) {
    composable<T> { entry -> if (!LocalLockCovered.current) content(entry) }
}

/**
 * The stack replacement [SessionRouting] made while a lock is armed, until it has settled on
 * screen. Such a navigation is instant ([SkeinNavHost]'s transitions), and the cover stays up
 * until the replaced stack's last frame is gone ([rememberLockCover]) — one frame, the same
 * whichever session opens, rather than a fixed delay that would itself tell them apart.
 */
internal class SessionTransition {
    /** The entry the replacement made; `null` once it is all that is visible. */
    var entryId: String? by mutableStateOf(null)

    fun isSessionRouting(target: NavBackStackEntry): Boolean = target.id == entryId
}

/**
 * [lockCoverShown] for the live composition. Two things beyond the predicate:
 *
 * - The root survives a recreation. After a rotation the Activity's first composition reads the
 *   back stack before `NavHost` has restored it, sees no root, and took that for a stack that
 *   is not the session's own — one frame of lock screen on every configuration change. The last
 *   root is saved, so the restored frame is judged by the stack it restores.
 * - A session replacement covers until it has settled.
 */
@Composable
private fun rememberLockCover(
    container: AppContainer,
    route: Route,
    lock: LockState,
    navController: NavHostController,
    transition: SessionTransition,
): Boolean {
    val backStack by navController.currentBackStack.collectAsState()
    val visible by navController.visibleEntries.collectAsState()
    val rootEntry = backStack.firstOrNull { it.destination !is NavGraph }
    var savedRoot by rememberSaveable { mutableStateOf<String?>(null) }
    var savedSession by rememberSaveable { mutableStateOf<String?>(null) }
    val root = rootEntry?.destination?.route ?: savedRoot
    val session = if (rootEntry != null) rootEntry.decoySession() else savedSession
    SideEffect {
        if (rootEntry != null) {
            savedRoot = root
            savedSession = session
        }
    }
    // Settled once nothing the replacement popped is still drawn: every visible entry is on
    // the back stack. Not "only the new root is visible" — a link claimed right after a real
    // unlock pushes its conversation over it at once, and the cover must not wait for that.
    val pending = transition.entryId
    val onStack = backStack.mapTo(HashSet()) { it.id }
    val settling = pending != null && visible.any { it.id !in onStack }
    LaunchedEffect(settling, pending) {
        if (pending != null && !settling && visible.isNotEmpty()) transition.entryId = null
    }
    val armedHint = remember { container.platform.appLockMarker.exists() }
    return lockCoverShown(route, lock, root, armedHint, session, settling)
}

/**
 * The platform's [UriHandler], with every open a trusted excursion. Every browser open in the
 * shared UI — a link preview, the privacy policy, a licence, the update download — goes
 * through `LocalUriHandler`, which the root provides as this, so none of them relocks the app
 * under Immediately and each is bounded like any other excursion.
 */
internal fun excursionUriHandler(delegate: UriHandler, excursions: TrustedExcursions?): UriHandler = object : UriHandler {
    override fun openUri(uri: String) {
        if (excursions == null) delegate.openUri(uri) else excursions.around { delegate.openUri(uri) }
    }
}

internal fun signedIn(route: Route, lock: LockState): Boolean = route is Route.ChatList && (lock == LockState.Off || lock == LockState.Real)

/**
 * The privacy policy in the language the app is shown in: the sign-in line, the chat list's
 * notice and the settings row all open this. Read from a string resource, so it follows
 * exactly the locale the rest of the copy resolved to.
 */
@Composable
private fun AppContainer.policyUrl(): String = endpoints.privacyUrl(stringResource(Res.string.privacy_policy_lang))

/**
 * The two routing effects, lifted out of [SkeinApp] — a move, not a change: both bodies are
 * exactly what they were, on the same triggers, in the same order.
 *
 * They are out here because [SkeinApp] is a list of destinations, and a graph that grows by
 * one entry per feature had reached detekt's `LongMethod` ceiling. These two are the only
 * parts of that function that are *not* a destination, so lifting them keeps the ceiling
 * meaningful instead of raising it — and it leaves the graph reading as nothing but the graph.
 *
 * A 401 from anywhere clears the session and routes here; so does `conn.close` and the
 * revocation path.
 */
@Composable
private fun SessionRouting(route: Route, lock: LockState, navController: NavHostController, transition: SessionTransition) {
    LaunchedEffect(route) {
        // Read ONCE, before anything moves: the stack's ROOT, the first entry above the graph.
        val root = navController.currentBackStack.value.firstOrNull { it.destination !is NavGraph }
        val target = sessionTarget(route, root?.destination?.route, root?.decoySession()) ?: return@LaunchedEffect
        navController.navigate(target) {
            // Every transition replaces the whole stack, whatever its root is — popping to a
            // hard-coded ChatListRoute was a silent no-op on a decoy stack, which left the
            // decoy under the sign-in screen for Back to walk into.
            root?.let { popUpTo(it.destination.id) { inclusive = true } }
        }
        // With a lock armed, the replacement is instant and covered until it settles. An
        // account with no lock keeps the ordinary fade between sign-in and the list.
        if (lock != LockState.Off) transition.entryId = navController.currentBackStackEntry?.id
    }
}

/**
 * What [SessionRouting] navigates to for [route], given the back stack's [root] route string —
 * the destination that REPLACES the whole stack, or `null` for "leave the stack where it is".
 *
 * It reads the ROOT, never the top. Every stack is rooted at [ChatListRoute], [DecoyRoute] or a
 * lone gate ([WelcomeRoute], [AuthRoute]), and a user can open Settings on top of either chat
 * list. Reading the top, a sign-out from the decoy's Settings popped to a [ChatListRoute] that
 * was not there, and a real unlock over a decoy stack kept it.
 */
internal fun sessionTarget(route: Route, root: String?, rootSession: String? = null): Any? = when (route) {
    Route.Welcome -> WelcomeRoute.takeUnless { root.isRoute(WELCOME) }
    Route.Auth -> AuthRoute.takeUnless { root.isRoute(AUTH) }
    Route.ChatList -> ChatListRoute.takeIf { root.isRoute(AUTH) || root.isRoute(WELCOME) || root.isRoute(DECOY) }
    is Route.Decoy -> DecoyRoute(route.session).takeUnless { stackMatches(route, root, rootSession) }
    Route.Locked -> ChatListRoute.takeIf { root.isRoute(AUTH) || root.isRoute(WELCOME) }
    Route.Loading -> null
}

/**
 * Whether the back stack belongs to the session [route] names: this decoy session's stack,
 * rooted at a [DecoyRoute] carrying its id, or a real one at [ChatListRoute]. Any other route
 * owns no stack of its own here.
 */
internal fun stackMatches(route: Route, root: String?, rootSession: String? = null): Boolean = when (route) {
    is Route.Decoy -> root.isRoute(DECOY) && rootSession == route.session
    Route.ChatList -> root.isRoute(CHAT_LIST)
    else -> true
}

/**
 * The decoy session a back-stack entry belongs to, or `null` for any other destination.
 */
private fun NavBackStackEntry.decoySession(): String? =
    if (destination.route.isRoute(DECOY)) runCatching { toRoute<DecoyRoute>().session }.getOrNull() else null

/**
 * Whether the lock overlay covers the host — and, with it, whether the host is taken out of the
 * semantics tree.
 */
internal fun lockCoverShown(
    route: Route,
    lock: LockState,
    root: String?,
    armedHint: Boolean,
    rootSession: String? = null,
    settling: Boolean = false,
): Boolean = when {
    route is Route.Locked -> true
    route is Route.Loading -> armedHint
    lock == LockState.Locked -> route is Route.ChatList || route is Route.Decoy
    lock == LockState.Real || lock == LockState.Decoy -> settling || !stackMatches(route, root, rootSession)
    else -> false
}

/**
 * `NavDestination.route` for an `@Serializable data object` is its fully-qualified class name,
 * and for a class with arguments that name followed by its argument pattern
 * (`…DecoyRoute/{session}`).
 */
private fun String?.isRoute(simpleName: String): Boolean {
    val name = this?.substringBefore('/')?.substringBefore('?') ?: return false
    return name == simpleName || name.endsWith(".$simpleName")
}

private const val CHAT_LIST = "ChatListRoute"
private const val DECOY = "DecoyRoute"
private const val AUTH = "AuthRoute"
private const val WELCOME = "WelcomeRoute"

/**
 * Search, in [galleryDestination]'s extension shape — lifted out of [SkeinApp] whole when the
 * app lock's overlay wiring took the graph past the method-length gate.
 */
private fun NavGraphBuilder.searchDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<SearchRoute> {
        SearchScreen(
            vm = viewModel { SearchViewModel(container) },
            onBack = { navController.popBackStack() },
            onOpenConversation = { cid -> navController.navigate(ConversationRoute(cid)) },
            /*
             * The jump, as one expression with no branch.
             *
             * A row this device holds carries a `seq`, and the ceiling is seeded from it with
             * no request of any kind. A row it does not hold has neither `seq` nor `local_id`,
             * so its server id travels instead and the conversation's ViewModel drains to it
             * through the ordinary `syncConversation`. This device's own unacknowledged send
             * has no `seq` either and no server id, so both arguments are null and the
             * conversation opens at its newest — which is exactly where a pending row is.
             */
            onJump = { row ->
                navController.navigate(
                    ConversationRoute(
                        cid = row.conversationId,
                        jumpToSeq = row.seq,
                        jumpToServerId = if (row.seq == null) row.serverId else null,
                    ),
                )
            },
        )
    }

/**
 * The decoy session's root: the chat list composable over producers that are empty under decoy
 * — no rows, no folders, no requests, archived or locked rows, and a status strip with only
 * "My story". Settings, search and New group open as they do in the real session, where the
 * guard refuses every account-scoped request.
 *
 * Nothing here reaches a conversation: there is no row to open, a new chat's lookup is
 * refused, and a link is never claimed (`signedIn` is false under decoy). No invite code is
 * passed, so one claimed before the relock cannot open its dialog here.
 */
private fun NavGraphBuilder.decoyDestination(container: AppContainer, navController: NavHostController) = lockAwareComposable<DecoyRoute> {
    ChatListScreen(
        vm = viewModel { ChatListViewModel(container) },
        onOpenConversation = {},
        onOpenSettings = { navController.navigate(SettingsRoute) },
        onNewGroup = { navController.navigate(CreateGroupRoute) },
        onOpenSearch = { navController.navigate(SearchRoute) },
        inviteCode = null,
        policyUrl = container.policyUrl(),
    )
}

@Composable
private fun InertWhileCovered(cover: Boolean) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(cover) {
        if (cover) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
    }
}

/**
 * First run: the introduction, ahead of the sign-in field.
 *
 * A `NavGraphBuilder` extension in [galleryDestination]'s shape.
 *
 * The screen is not handed [AppContainer]: [WelcomeScreen] takes one lambda, and everything
 * that can fail — the `sync_state` write — is on this side of that signature.
 */
private fun NavGraphBuilder.firstRunDestinations(container: AppContainer) {
    lockAwareComposable<WelcomeRoute> {
        WelcomeScreen(onDone = container::introductionSeen)
    }
}

/** The gallery destination, as a `NavGraphBuilder` extension rather than inline. */
private fun NavGraphBuilder.galleryDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<GalleryRoute> { entry ->
        val cid = entry.toRoute<GalleryRoute>().cid
        GalleryScreen(
            vm = viewModel(key = "gallery-$cid") { GalleryViewModel(container, cid) },
            onBack = { navController.popBackStack() },
            onViewImage = { localId -> navController.navigate(MediaViewerRoute(localId)) },
        )
    }

/**
 * The settings family: the hub and its seven pages, in [galleryDestination]'s extension shape —
 * eight registrations that would otherwise put the graph back over the method-length gate on
 * their own.
 */
private fun NavGraphBuilder.settingsDestinations(container: AppContainer, navController: NavHostController) {
    lockAwareComposable<SettingsRoute> {
        SettingsScreen(
            vm = viewModel { SettingsViewModel(container) },
            onBack = { navController.popBackStack() },
            onOpenProfile = { navController.navigate(ProfileRoute) },
            onOpenStarred = { navController.navigate(StarredRoute) },
            onOpenNotifications = { navController.navigate(NotificationsRoute) },
            onOpenPrivacy = { navController.navigate(PrivacyRoute) },
            onOpenChats = { navController.navigate(ChatsRoute) },
            onOpenDevices = { navController.navigate(DevicesRoute) },
            onOpenHelp = { navController.navigate(HelpRoute) },
            // Opened directly, never through a route of its own: there is no in-app page left,
            // only the document `HubRow.PrivacyPolicy` links to.
            policyUrl = container.policyUrl(),
        )
    }
    lockAwareComposable<ProfileRoute> {
        // Hoisted because the screen needs the store twice: once for its state, once for the
        // share seam. The same instance either way — see [settingsViewModel] for why the hub's
        // entry is what holds it.
        val vm = settingsViewModel(container, navController)
        ProfileScreen(
            vm = vm,
            onBack = { navController.popBackStack() },
            share = vm::shareLink,
        )
    }
    lockAwareComposable<NotificationsRoute> {
        NotificationsScreen(vm = settingsViewModel(container, navController), onBack = { navController.popBackStack() })
    }
    lockAwareComposable<PrivacyRoute> {
        PrivacyScreen(
            vm = settingsViewModel(container, navController),
            onBack = { navController.popBackStack() },
            onOpenBlocked = { navController.navigate(BlockedRoute) },
            onOpenAppLock = { navController.navigate(AppLockRoute) },
        )
    }
    lockAwareComposable<BlockedRoute> {
        BlockedScreen(vm = settingsViewModel(container, navController), onBack = { navController.popBackStack() })
    }
    lockAwareComposable<AppLockRoute> {
        // Its own ViewModel scope rather than the hub's, following [linkDeviceDestination]'s
        // own precedent: unlike Privacy's four fields, nothing here is read by any other
        // settings page, so there is no reason to share the hub's store, and every reason not
        // to — a page whose whole job is a secret PIN should not outlive its own back-stack
        // entry.
        AppLockScreen(vm = viewModel { AppLockViewModel(container) }, onBack = { navController.popBackStack() })
    }
    lockAwareComposable<ChatsRoute> {
        ChatsScreen(vm = settingsViewModel(container, navController), onBack = { navController.popBackStack() })
    }
    lockAwareComposable<DevicesRoute> {
        DevicesScreen(
            vm = settingsViewModel(container, navController),
            onBack = { navController.popBackStack() },
            onLinkDevice = { navController.navigate(LinkDeviceRoute()) },
        )
    }
    lockAwareComposable<HelpRoute> {
        HelpScreen(
            vm = settingsViewModel(container, navController),
            onBack = { navController.popBackStack() },
            onOpenAcknowledgements = { navController.navigate(AcknowledgementsRoute) },
        )
    }
    lockAwareComposable<AcknowledgementsRoute> {
        AcknowledgementsScreen(vm = settingsViewModel(container, navController), onBack = { navController.popBackStack() })
    }
}

/**
 * The hub's [SettingsViewModel], from a settings page.
 *
 * `getBackStackEntry(SettingsRoute)` names the entry the hub is composed in, and passing it as
 * the `ViewModelStoreOwner` is what makes `viewModel {}` return the instance that already
 * exists there instead of building a second one against this page's own entry. It is also what
 * makes the family's state die at the right moment: the store is cleared when the HUB leaves
 * the back stack, so a user who backs out of Settings entirely drops the device list and the
 * privacy values, and re-entering reads them again.
 */
@Composable
private fun settingsViewModel(container: AppContainer, navController: NavHostController): SettingsViewModel {
    // A page can open with no hub under it: a chat's sticker credit opens Acknowledgements.
    val hub = remember(navController) { runCatching { navController.getBackStackEntry(SettingsRoute) }.getOrNull() }
    val vm = if (hub == null || hub.lifecycle.currentState == Lifecycle.State.DESTROYED) {
        viewModel { SettingsViewModel(container) }
    } else {
        viewModel(viewModelStoreOwner = hub) { SettingsViewModel(container) }
    }
    LaunchedEffect(vm) { vm.dismissError() }
    return vm
}

private fun NavGraphBuilder.starredDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<StarredRoute> {
        StarredScreen(
            vm = viewModel { StarredViewModel(container) },
            onBack = { navController.popBackStack() },
            onJump = { row ->
                navController.navigate(
                    ConversationRoute(
                        cid = row.conversationId,
                        jumpToSeq = row.seq,
                        jumpToServerId = if (row.seq == null) row.serverId else null,
                    ),
                )
            },
        )
    }

/**
 * The locked chats, in [starredDestination]'s extension shape.
 *
 * The authentication happens inside the screen, not here, and the placement is the decision.
 * Gating at the navigation edge would mean the destination exists in the back stack having
 * already been authorised — so Back and forward, or a process death and restore, would return
 * to it unlocked. Asking on every composition of the screen is what makes "leaving discards the
 * unlock" true by construction rather than by a cleanup somebody has to remember.
 */
private fun NavGraphBuilder.lockedChatsDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<LockedChatsRoute> {
        LockedChatsScreen(
            vm = viewModel { ChatListViewModel(container) },
            onBack = { navController.popBackStack() },
            onOpenConversation = { cid -> navController.navigate(ConversationRoute(cid)) },
        )
    }

/**
 * Message requests, in [lockedChatsDestination]'s extension shape.
 *
 * It reuses [ChatListViewModel] for that screen's own reason: the same rows, the same
 * statement, the destination argument flipped — so a request renders with every column the
 * ordinary list computes rather than through a second, subtly different row. There is no
 * authentication in front of it, unlike the locked surface: a request is held back because the
 * user has not agreed to it, not because it is private from whoever is holding the phone.
 */
private fun NavGraphBuilder.requestsDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<RequestsRoute> {
        RequestsScreen(
            vm = viewModel { ChatListViewModel(container) },
            onBack = { navController.popBackStack() },
            onOpenConversation = { cid -> navController.navigate(ConversationRoute(cid)) },
        )
    }

private fun NavGraphBuilder.linkDeviceDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<LinkDeviceRoute> { entry ->
        LinkDeviceScreen(
            vm = viewModel { LinkDeviceViewModel(container) },
            onBack = { navController.popBackStack() },
            onLinked = { navController.popBackStack() },
            warned = entry.toRoute<LinkDeviceRoute>().warned,
            onOpenUser = { username ->
                navController.popBackStack()
                navController.navigate(UserPreviewRoute(username))
            },
        )
    }

/**
 * The profile preview, in [galleryDestination]'s extension shape.
 *
 * Keyed on the handle, so opening a second person's link while the first is on screen builds a
 * ViewModel aimed at the second rather than reusing one that has already resolved the first —
 * the same rule `ConversationRoute`'s jump key follows, for the same reason.
 *
 * `onOpenConversation` replaces this screen instead of stacking on it: once the DM is open the
 * preview has done its job, and Back from a conversation belongs on the chat list rather than
 * on a profile card with a button that would find the very same conversation again.
 */
private fun NavGraphBuilder.userPreviewDestination(container: AppContainer, navController: NavHostController) =
    lockAwareComposable<UserPreviewRoute> { entry ->
        val username = entry.toRoute<UserPreviewRoute>().username
        UserPreviewScreen(
            vm = viewModel(key = "user-$username") { UserPreviewViewModel(container, username) },
            onBack = { navController.popBackStack() },
            onOpenConversation = { cid ->
                navController.popBackStack(ChatListRoute, inclusive = false)
                navController.navigate(ConversationRoute(cid))
            },
        )
    }

@Composable
private fun CodeLinkRouting(codeLinks: LinkInbox<Unit>?, signedIn: Boolean, navController: NavHostController) {
    val inbox = codeLinks ?: return
    val pending by inbox.pending.collectAsState()
    LaunchedEffect(pending, signedIn) {
        // `== null` rather than an elvis, because what this inbox carries is `Unit`: there is
        // no value to bind and the claim itself is the whole of the question.
        if (inbox.claim(signedIn) == null) return@LaunchedEffect
        navController.popBackStack(ChatListRoute, inclusive = false)
        navController.navigate(LinkDeviceRoute(warned = true))
    }
}

/**
 * A profile link opens the preview.
 *
 * [DeepLinkRouting]'s shape and its back-stack rule — pop to the chat list first, so Back from
 * a surface reached by a link lands on the list rather than exiting the app or piling previews
 * on top of each other when a link is tapped twice.
 *
 * What it navigates to is a preview and never an action: the destination performs one
 * rate-limited lookup and draws a profile, and the DM it can lead to takes a further
 * deliberate tap.
 */
@Composable
private fun UserLinkRouting(userLinks: LinkInbox<String>?, signedIn: Boolean, navController: NavHostController) {
    val inbox = userLinks ?: return
    val pending by inbox.pending.collectAsState()
    LaunchedEffect(pending, signedIn) {
        // Taken and cleared in one call, and only behind [signedIn] — see `LinkInbox.claim`.
        val username = inbox.claim(signedIn) ?: return@LaunchedEffect
        navController.popBackStack(ChatListRoute, inclusive = false)
        navController.navigate(UserPreviewRoute(username))
    }
}

/** An invite link opens the join dialog on the chat list, pre-filled. */
@Composable
private fun InviteLinkRouting(
    joinLinks: LinkInbox<String>?,
    signedIn: Boolean,
    navController: NavHostController,
    onCode: (String) -> Unit,
) {
    val inbox = joinLinks ?: return
    val pending by inbox.pending.collectAsState()
    LaunchedEffect(pending, signedIn) {
        val code = inbox.claim(signedIn) ?: return@LaunchedEffect
        navController.popBackStack(ChatListRoute, inclusive = false)
        onCode(code)
    }
}

/**
 * Deep-link routing: navigate to Conversation from the chat-list start destination, so the
 * back stack after a deep-link open is ChatList → Conversation and Back returns to the list
 * rather than exiting the app — including when a different conversation was already open.
 */
@Composable
private fun DeepLinkRouting(deepLinks: LinkInbox<String>?, signedIn: Boolean, navController: NavHostController) {
    val inbox = deepLinks ?: return
    val pending by inbox.pending.collectAsState()
    LaunchedEffect(pending, signedIn) {
        val cid = inbox.claim(signedIn) ?: return@LaunchedEffect
        navController.popBackStack(ChatListRoute, inclusive = false)
        navController.navigate(ConversationRoute(cid))
    }
}

/**
 * The version gate, the last child of the root Box, for [CallHost]’s reason exactly.
 *
 * Not a navigation destination, and that is the decision rather than the convenience.
 */
@Composable
private fun UpdateGate(container: AppContainer) {
    val foregrounded by container.foregrounded.collectAsState()
    val state by container.updateState.collectAsState()

    LaunchedEffect(foregrounded) {
        if (foregrounded) container.refreshUpdateState()
    }

    (state as? chat.skein.data.UpdateState.Blocked)?.let { UpdateBlockedOverlay(it.downloadUrl) }
}

@Composable
private fun CallHost(container: AppContainer, content: @Composable () -> Unit) {
    content()
    CallOverlay(container.callController, container.platform.callVideo)
}
