package chat.skein.ui

import kotlinx.serialization.Serializable

/**
 * The destinations. Navigation Compose with `@Serializable` type-safe routes rather than a
 * hand-rolled `when`, because the hand-rolled version needs a hand-written `Saver` to survive
 * process death — and this app pays attention to process death everywhere else.
 */
@Serializable
data object AuthRoute

@Serializable
data object ChatListRoute

/**
 * The decoy session's root — a distinct destination, never [ChatListRoute], because `signedIn`
 * gates the link claimers on the chat list and a decoy that reused it could claim a parked
 * `skein://c/{cid}` into the real conversation. It draws the chat list composable over
 * producers that are empty under decoy. Reached only by `SessionRouting` replacing the whole
 * stack when [chat.skein.Route.Decoy] arrives.
 *
 * [session] is the decoy session this stack belongs to: one stack, and every ViewModel on it,
 * per decoy session. A new decoy session never inherits the last one's stack, whose pages may
 * have been refreshed under the lock, where the guard admits everything.
 */
@Serializable
data class DecoyRoute(val session: String)

/**
 * The introduction: three screens saying what Skein is, ahead of the email field.
 *
 * A `data object` carrying nothing, and here that is more than [SearchRoute]'s convenience —
 * there is nothing about a person on these screens at all. They are drawn from string resources
 * and hold no repository, make no request and reach no [chat.skein.AppContainer], because they
 * are the first thing a new install shows and a crash on them is a 100% crash rate for
 * everybody who has never used the product.
 */
@Serializable
data object WelcomeRoute

/**
 * A conversation, optionally opened at a message rather than at the first unread one.
 *
 * Both jump arguments are nullable with a default, so every existing
 * `navigate(ConversationRoute(cid))` compiles and behaves exactly as it did.
 */
@Serializable
data class ConversationRoute(val cid: String, val jumpToSeq: Long? = null, val jumpToServerId: String? = null)

@Serializable
data object SettingsRoute

/**
 * Settings > Profile: the avatar, the display name, the immutable `@username` and the about
 * line.
 *
 * Its own screen rather than a card on the hub because it is the one settings surface with
 * text fields and a save: a keyboard opening over a list of navigation rows is a different
 * kind of page from the list, and the hub's card is a summary that opens it rather than an
 * editor embedded in it.
 */
@Serializable
data object ProfileRoute

/**
 * Settings > Notifications: pause-all with its end time, and the door into the platform's own
 * per-category sound and importance settings.
 *
 * Its own screen because "why is my phone quiet" is a question a user arrives with, and an
 * answer they have to scroll past Privacy to find is an answer they do not get.
 */
@Serializable
data object NotificationsRoute

/**
 * Settings > Privacy: read receipts, last seen, the two-step PIN, and the row leading to
 * [BlockedRoute].
 */
@Serializable
data object PrivacyRoute

/**
 * Settings > Privacy > Blocked contacts: the list, and unblock.
 *
 * A list, not a setting, and that is why it is a route at all.
 */
@Serializable
data object BlockedRoute

@Serializable
data object AppLockRoute

/**
 * Settings > Chats: this device's default wallpaper.
 *
 * One row today, and a page anyway, because the tree is the same tree on every client and
 * "Chats" is where per-conversation presentation defaults belong. The web omits this row
 * entirely rather than opening an empty page — a background is a thing the browser does not
 * have.
 */
@Serializable
data object ChatsRoute

/** Settings > Linked devices: link a device, the list, and revoke. */
@Serializable
data object DevicesRoute

/** Settings > Help: the app version, and Report a problem. */
@Serializable
data object HelpRoute

/**
 * Settings › Help › Acknowledgements: every listed sticker pack's credit, and the client's own
 * static font entry. Carries no arguments, [HelpRoute]'s own reason — it reads the local
 * sticker catalog mirror and needs no more.
 *
 * Reachable from two places: [HelpRoute] itself, and the sticker picker's credit line
 * (`StickerSheet`'s `onOpenAcknowledgements`) — a `NavHost` with one flat graph, so both
 * `navigate(AcknowledgementsRoute)` calls land on the same destination with no nested-graph
 * plumbing either needs to know about.
 */
@Serializable
data object AcknowledgementsRoute

/**
 * Create group. Carries no arguments: the whole attempt, including the creation key that must
 * survive a retry, lives in the ViewModel.
 */
@Serializable
data object CreateGroupRoute

@Serializable
data class MemberListRoute(val cid: String)

/**
 * The full-screen image viewer, reached by tapping a photo.
 *
 * It carries the message's `local_id` — which is the attachment's primary key, 1:1 — rather
 * than a file path: a path is this device's private business and would go stale the moment the
 * acknowledged upload moved out of `filesDir/outbox` into the cache, whereas the id survives
 * every one of those moves and is what the store is keyed on.
 */
@Serializable
data class MediaViewerRoute(val localId: String)

@Serializable
data class GalleryRoute(val cid: String)

/**
 * The thread screen: one root message and its direct replies.
 *
 * It carries the root's `local_id`, for the reason [MediaViewerRoute] carries one: a local id
 * is assigned at compose time and never changes, whereas `server_id` is null until the
 * acknowledgement lands — and a route argument that is null for the first second of a message's
 * life is a route that cannot be built from the row that is on screen. `threadPage` binds
 * `:root` as a server id, so [ThreadViewModel] resolves one to the other; that resolution is a
 * point lookup on the row it is already rendering.
 */
@Serializable
data class ThreadRoute(val cid: String, val rootLocalId: String)

/** Search, reached from the persistent field on the chat list. */
@Serializable
data object SearchRoute

/** Linking a device, reached from Settings > Devices. */
@Serializable
data class LinkDeviceRoute(val warned: Boolean = false)

/**
 * The starred messages list, reached from Settings.
 *
 * From Settings rather than from the chat list, and that is a decision: `ChatListHeader` holds
 * one `IconButton` and the search pill and has no overflow menu, so adding one for a
 * destination a user opens occasionally would put a permanent affordance on the most-looked-at
 * surface in the product. Settings is where the other occasional destinations already are.
 */
@Serializable
data object StarredRoute

/**
 * The locked chats, reached from the chat list's own row.
 *
 * A `data object` carrying nothing, and — like [StarredRoute] — because there IS nothing to
 * carry: the locked set is device-local state read from a repository, never a filter passed
 * through navigation. That matters more here than there. A route argument survives process
 * death in the back stack, so a locked conversation id travelling as one would put the very
 * thing the lock hides into restorable navigation state, reachable by a link.
 */
@Serializable
data object LockedChatsRoute

/** Somebody's profile, reached by a link, a scan or a handle. */
@Serializable
data class UserPreviewRoute(val username: String)

/**
 * Message requests, reached from the chat list's own row.
 *
 * A `data object` carrying nothing, for [LockedChatsRoute]'s first reason: there is nothing to
 * carry. The list is `chatList` with its destination argument flipped, read from the store as a
 * Flow, so there is no filter, no scope and no cursor that could survive process death in the
 * back stack as a stale value.
 */
@Serializable
data object RequestsRoute
