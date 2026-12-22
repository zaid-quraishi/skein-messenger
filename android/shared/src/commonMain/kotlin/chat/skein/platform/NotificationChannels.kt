package chat.skein.platform

/*
 * Which channel a notification is posted to, and whether it is posted at all.
 *
 * Lives in common code for the same reason `NotificationContent` does: `:androidApp` has no
 * test source set, so anything asserted on the JVM has to be decidable here. What is left on
 * the Android side is `NotificationChannel` construction and `NotificationManager`, which only
 * a device can prove.
 */

/**
 * How loudly a channel announces itself. Two values, because that is how many the three
 * channels between them need — mapped to `NotificationManager.IMPORTANCE_*` in
 * `AndroidNotifier`, which is the only place an Android constant belongs.
 */
enum class ChannelImportance { HIGH, LOW }

/**
 * A channel as the application defines it. [id] is the load-bearing field: see
 * [NotificationChannels.DIRECT].
 */
data class NotificationChannelSpec(val id: String, val title: String, val importance: ChannelImportance)

/**
 * The three categories, and the constraint that governs all of them.
 *
 * Adding a channel is safe; changing an existing one is not. `ensureChannels` returns early
 * when a channel exists — and Android ignores a redefinition of an existing channel id anyway.
 * Those are two independent reasons the same thing is true, which is why renaming or
 * re-importancing [direct] is not a change with a migration cost but a no-op on precisely the
 * devices that already have users on them. It would also look completely correct on every
 * emulator and every fresh install, because a first run shows whatever definition it is given.
 * Getting this backwards is invisible in development and permanent in production.
 */
object NotificationChannels {
    const val DIRECT: String = "messages"

    /** Groups. */
    const val GROUPS: String = "groups"

    /**
     * Delivery without alerting. New, `IMPORTANCE_LOW`, no sound. Nothing routes here
     * automatically: it exists so a user who wants a category quiet has a channel to have it
     * on, and the routing preference that fills it is the platform's own — this application
     * ships no in-app importance control.
     */
    const val SILENT: String = "silent"

    val ALL: List<NotificationChannelSpec> = listOf(
        NotificationChannelSpec(DIRECT, "Messages", ChannelImportance.HIGH),
        NotificationChannelSpec(GROUPS, "Group messages", ChannelImportance.HIGH),
        NotificationChannelSpec(SILENT, "Silent", ChannelImportance.LOW),
    )

    /**
     * The channel for a conversation, from its `type`.
     *
     * The type comes from the local `conversation` row this device already read to build the
     * notification's title and lines. The push payload gains nothing from this and stays
     * content-free: it carries a conversation id, no sender, no body, and — the thing this
     * function exists to keep true — no category. A payload for a group message stays
     * byte-identical to one for a DM.
     */
    fun forType(type: String): String = if (type == "dm") DIRECT else GROUPS

    /**
     * The channel identifier of one conversation's own channel.
     *
     * The `conv:` prefix is the whole of the collision argument. [direct], [GROUPS] and
     * [silent] are `messages`, `groups` and `silent`, and none of them contains a colon — so no
     * conversation id, whatever a server ever allocates, can derive an identifier equal to one
     * of the three.
     */
    fun conversationChannelId(cid: String): String = "conv:$cid"

    /**
     * Which channel a conversation's notification is posted to.
     *
     * [forType] is unchanged and is still the fallback, so a conversation with no channel of
     * its own behaves exactly as it does today — the uncustomised case is not a new path, it is
     * the old one. [hasOwnChannel] is asked of the platform at post time and is never a stored
     * flag: the channel's existence is the whole of the state, so there is nothing here that
     * can disagree with the platform about whether a conversation is customised.
     */
    fun forConversation(cid: String, type: String, hasOwnChannel: Boolean): String =
        if (hasOwnChannel) conversationChannelId(cid) else forType(type)
}

/**
 * Creates every channel that does not exist yet, and is safe to call on every post.
 *
 * @param exists whether the platform already holds a channel with that id.
 * @param create creates it. Called only for an absent id — see [NotificationChannels] for
 *  why an existing one is left strictly alone.
 */
fun ensureChannels(exists: (String) -> Boolean, create: (NotificationChannelSpec) -> Unit) {
    NotificationChannels.ALL.forEach { if (!exists(it.id)) create(it) }
}

/**
 * Whether this device posts nothing for a conversation right now.
 *
 * Both inputs are end instants compared against [now], never flags, and they answer different
 * questions:
 *
 * * [mutedUntil] is server state on the conversation's participant row and decides whether this
 *   user is woken on every device they own.
 * * [pausedUntil] is device-local and decides whether this handset posts at all, for a bounded
 *   stretch, across every conversation.
 */
fun notificationSuppressed(
    mutedUntil: Long?,
    pausedUntil: Long?,
    now: Long,
    mentioned: Boolean = false,
    request: Boolean = false,
    foregroundConversationOpen: Boolean = false,
    archived: Boolean = false,
): Boolean = foregroundConversationOpen || request ||
    (!mentioned && mutedUntil != null && mutedUntil > now) ||
    (!mentioned && archived) ||
    (pausedUntil != null && pausedUntil > now)

enum class MuteChoice { EightHours, OneWeek, Always }

/**
 * Mute "always" is a far-future instant, not a second flag; expiry stays a comparison.
 * 2100-01-01.
 */
const val FAR_FUTURE = 4_102_444_800_000L

/** The `muted_until` a [choice] made at [now] writes. */
fun muteUntil(choice: MuteChoice, now: Long): Long = when (choice) {
    MuteChoice.EightHours -> now + 8 * SilenceDurations.HOUR_MS
    MuteChoice.OneWeek -> now + 7 * 24 * SilenceDurations.HOUR_MS
    MuteChoice.Always -> FAR_FUTURE
}

/** Whether a chat is muted right now: a timed mute that has run out reads as unmuted. */
fun isMuted(mutedUntil: Long?, now: Long): Boolean = mutedUntil != null && mutedUntil > now

/**
 * The one set of silence durations in the product.
 *
 * Deliberately shared vocabulary: per-conversation mute already speaks in an end instant
 * (`muted_until`, expiry by comparison, no second flag) and pause all speaks the same way, so
 * a user learns one set of durations rather than two that drift apart. Every entry is bounded
 * — there is no "until I turn it back on" for a pause, because that is the option whose
 * failure mode is a phone that has been silent for a week.
 */
object SilenceDurations {
    const val HOUR_MS: Long = 60L * 60L * 1000L

    /** Label to length, in the order they are offered. */
    val PRESETS: List<Pair<String, Long>> = listOf(
        "1 hour" to HOUR_MS,
        "8 hours" to 8L * HOUR_MS,
        "24 hours" to 24L * HOUR_MS,
    )
}
