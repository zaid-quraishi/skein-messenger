package chat.skein.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import chat.skein.AppContainer
import chat.skein.android.R
import chat.skein.data.SyncKeys
import chat.skein.platform.ChannelImportance
import chat.skein.platform.ForegroundConversationHolder
import chat.skein.platform.NotificationChannels
import chat.skein.platform.Notifier
import chat.skein.platform.SummaryAfterClear
import chat.skein.platform.TrustedExcursions
import chat.skein.platform.UNNAMED_CONVERSATION
import chat.skein.platform.buildNotification
import chat.skein.platform.ensureChannels
import chat.skein.platform.notificationSuppressed
import chat.skein.platform.summaryAfterClear
import chat.skein.platform.unreadCount

/**
 * Reads only the local database after sync: conversation name, sender names and previews come
 * from `conversation`, `user` and `message` — never from the push payload, which carries
 * nothing but a conversation id.
 */
class AndroidNotifier(private val context: Context, private val container: AppContainer) : Notifier {

    private val foreground = ForegroundConversationHolder()

    /**
     * The platform's notification-settings screens are trusted excursions for the app lock:
     * opening one from Settings must not relock the app.
     */
    private val excursions: TrustedExcursions get() = container.platform.excursions ?: TrustedExcursions()

    override fun enterConversation(conversationId: String): Any = foreground.enter(conversationId)

    override fun leaveConversation(token: Any) = foreground.leave(token)

    override suspend fun postFor(conversationId: String) = container.appLock.postUnlessQuiet { preparePost(conversationId) }

    /** [postFor]'s reads and build; the post itself is what it returns, or `null` for none. */
    private suspend fun preparePost(conversationId: String): (() -> Unit)? {
        val me = container.session.peek()?.userId ?: return null

        // Suppression. The push still arrives, the wake still happens and sync still commits —
        // muting suppresses the visible notification only.
        val foregroundConversationOpen = container.foregrounded.value && foreground.value == conversationId
        if (!hasPermission()) return null

        val conversation = container.write.write {
            container.db.conversationQueries.byId(conversationId).executeAsOneOrNull()
        } ?: return null
        val participant = container.write.write {
            container.db.participantQueries.mine(conversationId, me).executeAsOneOrNull()
        }
        val pausedUntil = container.session.get(SyncKeys.NOTIFICATIONS_PAUSED_UNTIL)?.toLongOrNull()
        /*
         * The mention gate. Asked at post time against the same read watermark `newestUnread`
         * uses, so a mention the user has already read pierces nothing — and asked here, where
         * mute is enforced, because the server pushes to muted conversations regardless (a wake
         * also serves convergence) and the visible notification is the only thing mute ever
         * suppressed.
         */
        val mentioned = container.write.write {
            container.db.mentionQueries.mentionsMeUnread(me, conversationId).executeAsOne()
        }
        /*
         * The message-request gate, decided in the same pure function as mute, pause and the
         * mention pierce — see [notificationSuppressed] for why the row belongs there rather
         * than at `EventApplier`'s call site.
         *
         * The value is read from the row this function already loaded, and it is already
         * correct: `EventApplier` awaits `syncMetadata()` on first sight before it calls here,
         * so `request` is committed by the time this runs.
         */
        if (
            notificationSuppressed(
                mutedUntil = participant?.muted_until,
                pausedUntil = pausedUntil,
                now = System.currentTimeMillis(),
                mentioned = mentioned,
                request = conversation.request == 1L,
                foregroundConversationOpen = foregroundConversationOpen,
                archived = conversation.archived_at != null,
            )
        ) {
            return null
        }

        val unread = container.messages.newestUnread(conversationId, me, MAX_LINES)
        if (unread.isEmpty()) return null

        /*
         * Chat lock. Asked here, after every suppression rule and before the first string is
         * resolved: a locked chat that is muted, paused or already on screen still posts
         * nothing, and only the RENDERING differs for the rest.
         */
        if (container.chatLock.isLockedInStore(conversationId)) return lockedPost(conversationId, conversation.type)

        // One read for every name this notification needs — the peer for a DM's title and each
        // distinct author for its lines — rather than a query per line inside the builder,
        // which would also have had to be a suspending lambda.
        val names = container.write.write {
            val wanted = unread.mapNotNull { it.sender_id }.toMutableSet()
            val peerId = if (conversation.type == "dm") {
                container.db.participantQueries.peerWatermarks(conversationId, me).executeAsOneOrNull()?.user_id
            } else {
                null
            }
            peerId?.let(wanted::add)
            peerId to wanted.associateWith { id ->
                // Blank is "not held", not a name: `WireUser.toLocal` falls back display_name
                // → username → "", so a row can exist and still say nothing, and an empty
                // `Person` name reads worse than the neutral word.
                container.db.userQueries.byId(id).executeAsOneOrNull()
                    ?.let { it.display_name.ifBlank { it.username } }
                    ?.ifBlank { null }
            }
        }

        val content = buildNotification(
            conversationId = conversationId,
            type = conversation.type,
            title = conversation.title,
            peerName = names.first?.let { names.second[it] },
            unread = unread,
            // The same watermark `newestUnread` reads for the lines.
            unreadCount = unreadCount(conversation.last_seq, conversation.local_read_seq),
            now = System.currentTimeMillis(),
            name = { id -> names.second[id] },
        ) ?: return null

        val channel = NotificationChannels.forConversation(
            cid = conversationId,
            type = conversation.type,
            hasOwnChannel = conversationChannelExists(conversationId),
        )

        ensureChannels()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").setKey(me).build())
            .setConversationTitle(content.conversationTitle)
            .setGroupConversation(content.isGroup)
        content.lines.forEach { line ->
            style.addMessage(line.body, line.timestamp, Person.Builder().setName(line.senderName).setKey(line.senderId).build())
        }

        val notification = baseBuilder(conversationId, channel)
            .setStyle(style)
            .setContentTitle(content.title)
            // Arithmetic over `seq`, never a row count — which is why a system message still
            // counts here despite contributing no line above.
            .setNumber(content.unreadCount.toInt())
            // No per-conversation `setGroup`: `baseBuilder` puts every chat in GROUP_KEY, so
            // the platform bundles them under the one summary. A group per chat left the
            // summary childless, standing in the shade as its own item.
            .build()

        // The post itself, run by `postUnlessQuiet` only after its second `al_quiet` read.
        return {
            val manager = NotificationManagerCompat.from(context)

            /*
             * Checked again, immediately before posting, and not only at the top of this
             * function.
             *
             * Two reasons, and lint's complaint is the smaller one. The larger: this function
             * performs several suspending database reads between the early return and here, and
             * POST_NOTIFICATIONS can be revoked in that window
             *
             * whole wake path down with it, losing the sync that had already committed. The
             * narrower check closes that window.
             */
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                manager.notify(conversationId.hashCode(), notification)
                // The summary rides the channel of the notification that raised it. A channel
                // the user disabled must post nothing rather than have its content reappear
                // under a channel they left on, and a summary pinned to one channel would do
                // exactly that.
                manager.notify(SUMMARY_ID, summary(channel, conversationId.hashCode() to content.title))
            }
        }
    }

    /**
     * A locked conversation's notification: the app's own "New message" and nothing else.
     *
     * The obvious three are refused — no conversation name, no sender, no body — and then two
     * more that a "no content" reading would leave in. The tap goes nowhere: the content intent
     * is the summary's cid-less one, so this opens the app rather than the conversation,
     * because a notification that deep-linked straight into a locked chat would walk past the
     * credential prompt that is the entire feature, and would do it from the lock screen. And
     * there is no `setNumber`: a count beside a name is a detail, a count beside "New message"
     * is still how much was said.
     */
    private fun lockedPost(conversationId: String, type: String): () -> Unit {
        ensureChannels()
        val channel = NotificationChannels.forType(type)
        val title = context.getString(R.string.notification_locked_chat)
        val notification = baseBuilder(null, channel)
            .setContentTitle(title)
            .build()

        // Returned, not run: [postFor]'s gate reads `al_quiet` again before it runs this.
        return {
            // The same revocation window `postFor` guards against, for the same reason and
            // with the same narrowness: suspending reads ran between the check at the top and
            // here.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                val manager = NotificationManagerCompat.from(context)
                // The same id an unlocked post would use, so locking a conversation whose
                // notification is already showing replaces it in place on the next message,
                // and [clear] still cancels it.
                manager.notify(conversationId.hashCode(), notification)
                manager.notify(SUMMARY_ID, summary(channel, conversationId.hashCode() to title))
            }
        }
    }

    /**
     * Clearing. A manual swipe removes the notification without changing the read watermark, so
     * the conversation still shows unread in the chat list.
     */
    override suspend fun clear(conversationIds: Collection<String>) {
        val manager = NotificationManagerCompat.from(context)
        val ids = conversationIds.mapTo(mutableSetOf()) { it.hashCode() }
        val active = activeChildren().mapTo(mutableSetOf()) { it.id }
        ids.forEach(manager::cancel)
        when (summaryAfterClear(active, ids)) {
            SummaryAfterClear.NoOp -> Unit
            SummaryAfterClear.CancelSummary -> manager.cancel(SUMMARY_ID)
            SummaryAfterClear.Repost -> container.appLock.postUnlessQuiet { resummarise() }
        }
    }

    /**
     * The summary re-post [clear] hands the quiet gate, prepared after its first read: the
     * children are re-read here, so one cancelled meanwhile is not listed, and with none left
     * the "post" is the summary's cancel. GROUP_ALERT_CHILDREN keeps the re-post silent.
     */
    private fun resummarise(): () -> Unit {
        val remaining = activeChildren()
        return {
            val manager = NotificationManagerCompat.from(context)
            if (remaining.isEmpty()) {
                manager.cancel(SUMMARY_ID)
            } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { manager.notify(SUMMARY_ID, summary(remaining.first().channelOrCategory(), null)) }
            }
        }
    }

    /** Every session-ending path reaches this: see [Notifier.clearAll]. */
    override fun clearAll() {
        NotificationManagerCompat.from(context).cancelAll()
    }

    override fun openChannelSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            // Pre-O has no channels and therefore no channel screen; the app's own settings
            // page is where its notification switch lives, which is the same question asked at
            // the only granularity that platform has.
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", context.packageName, null))
        }
        // Started from a ViewModel, so there is no Activity on the stack to attach to.
        runCatching { excursions.around { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }

    override fun openConversationChannelSettings(conversationId: String, type: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Pre-O has no channels at all, so there is nothing to mint and nothing to deep
            // link to; the app-level notification screen is the same question at the only
            // granularity that platform has.
            openChannelSettings()
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val id = NotificationChannels.conversationChannelId(conversationId)
        ensureChannels()
        if (manager.getNotificationChannel(id) == null) {
            val category = manager.getNotificationChannel(NotificationChannels.forType(type))
            manager.createNotificationChannel(
                NotificationChannel(id, CONVERSATION_CHANNEL_TITLE, category?.importance ?: NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { excursions.around { context.startActivity(intent) } }
    }

    /**
     * Deletion where membership ends.
     *
     * Deleting a channel is not a reset, and the platform documents that. Android restores a
     * deleted channel's settings when a channel with the same identifier is created again, so
     * rejoining this conversation and customising it again recovers the earlier tone rather
     * than starting from the default. That is the defined outcome — the user chose that sound
     * and nothing here discarded it — and it is written down because "delete" reads as the
     * opposite: a rejoined group playing an old sound must be understood rather than reported
     * as a bug.
     */
    override fun deleteConversationChannel(conversationId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.deleteNotificationChannel(NotificationChannels.conversationChannelId(conversationId)) }
    }

    /**
     * The whole of `hasOwnChannel` — asked of the platform, every post, and stored nowhere.
     *
     * Creates nothing: minting is [openConversationChannelSettings]'s and only its. Pre-O has
     * no channels, so no conversation has one and every notification takes the category
     * fallback, which is the behaviour that platform already had.
     */
    private fun conversationChannelExists(conversationId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.getNotificationChannel(NotificationChannels.conversationChannelId(conversationId)) != null
    }

    /**
     * The group's summary: the platform bundles every chat under it, so it never shows as an
     * item of its own. One InboxStyle line per chat in the shade, each the title that child was
     * POSTED with — never a title re-read from the store — so a locked chat's line stays "New
     * message". [posting] is the child being posted right now, which `activeNotifications` may
     * not list yet. GROUP_ALERT_CHILDREN: only a chat alerts, never the summary or its re-post.
     */
    private fun summary(channel: String, posting: Pair<Int, CharSequence>?): Notification {
        val titles = activeChildren()
            .filter { it.id != posting?.first }
            .mapNotNull { it.postedTitle() }
            .plus(listOfNotNull(posting?.second))
        val style = NotificationCompat.InboxStyle()
        titles.forEach(style::addLine)
        return baseBuilder(null, channel)
            .setContentTitle(UNNAMED_CONVERSATION)
            .setStyle(style)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .build()
    }

    /**
     * This app's chat notifications in the shade: the group's children, not the summary and
     * not the account-security or call notifications, which are in no group.
     */
    private fun activeChildren(): List<StatusBarNotification> {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList()
        return runCatching { manager.activeNotifications.toList() }.getOrDefault(emptyList())
            .filter { it.id != SUMMARY_ID && it.notification.group == GROUP_KEY }
    }

    private fun StatusBarNotification.postedTitle(): CharSequence? =
        notification.extras.getCharSequence(NotificationCompat.EXTRA_CONVERSATION_TITLE)
            ?: notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)

    private fun StatusBarNotification.channelOrCategory(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) notification.channelId else NotificationChannels.DIRECT

    private fun baseBuilder(conversationId: String?, channel: String): NotificationCompat.Builder {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse("skein://c/${conversationId.orEmpty()}")
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            context,
            conversationId?.hashCode() ?: 0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pending)
            .setGroup(GROUP_KEY)
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannels(
            exists = { manager.getNotificationChannel(it) != null },
            create = { spec ->
                val importance = when (spec.importance) {
                    ChannelImportance.HIGH -> NotificationManager.IMPORTANCE_HIGH
                    ChannelImportance.LOW -> NotificationManager.IMPORTANCE_LOW
                }
                manager.createNotificationChannel(
                    NotificationChannel(spec.id, spec.title, importance).apply {
                        // IMPORTANCE_LOW is already silent; saying so explicitly keeps the
                        // "delivery without alerting" promise from depending on a platform
                        // default that has moved before.
                        if (spec.importance == ChannelImportance.LOW) setSound(null, null)
                    },
                )
            },
        )
    }

    private fun hasPermission(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val GROUP_KEY = "chat.skein.messages"
        const val SUMMARY_ID = 1
        const val MAX_LINES = 5L

        /**
         * The name shown beside a conversation's own channel in the platform's list.
         *
         * Deliberately not the conversation's title. A channel name is a durable string the
         * platform keeps and re-shows after the deletion above, a group can be renamed at any
         * time by anybody, and a DM has no title at all by database constraint — so a name
         * copied from the row would be wrong on the day it changed and would need a
         * reconciliation nothing else here has. The user reaches this screen from the
         * conversation they were looking at, which is what tells them which one it is.
         */
        const val CONVERSATION_CHANNEL_TITLE = "This conversation"
    }
}
