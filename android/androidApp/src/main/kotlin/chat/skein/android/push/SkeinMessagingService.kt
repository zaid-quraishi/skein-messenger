package chat.skein.android.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import chat.skein.AppContainer
import chat.skein.ClientLog
import chat.skein.android.R
import chat.skein.android.SkeinApplication
import chat.skein.outbox.OutboxEvent
import chat.skein.sync.SyncReason
import chat.skein.sync.WakeRoute
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * The wake path.
 *
 * Payloads are data-only and content-free: a message wake `{"t":"m","cid":…}` at high priority,
 * a read wake `{"t":"r","read_cid":…}` at normal priority, and a link wake `{"t":"l"}`.
 */
class SkeinMessagingService : FirebaseMessagingService() {

    /**
     * Which wake this is is decided by [WakeRoute.of] in common code, so a JVM test proves a
     * read wake can never take the message path, which is the one that posts.
     */
    override fun onMessageReceived(message: RemoteMessage) {
        val app = applicationContext as? SkeinApplication ?: return
        val container = app.container

        when (val route = WakeRoute.of(message.data)) {
            // A link wake carries no cid on purpose — it is about the ACCOUNT, not a
            // conversation. No sync, no drain: the device list is server truth and Settings >
            // Devices re-reads it on open.
            WakeRoute.Link -> runBlocking {
                withTimeoutOrNull(WAKE_BUDGET) {
                    container.appLock.postUnlessQuiet { { postLinkNotification() } }
                }
            }

            is WakeRoute.Read -> onReadWake(container, route.conversationId)

            is WakeRoute.Message -> onMessageWake(container, route.conversationId)

            WakeRoute.Ignore -> Unit
        }
    }

    /**
     * The read wake: the user read a chat on another device while this one had no live socket.
     * Run the conversation delta — which moves myRead and clears every chat on its pages that
     * is now read — then clear the named one. Never posts, so a read wake can never alert; it
     * is sent at normal priority for that reason.
     */
    private fun onReadWake(container: AppContainer, cid: String) {
        runBlocking {
            withTimeoutOrNull(WAKE_BUDGET) {
                if (!container.mayWake()) return@withTimeoutOrNull
                runCatching { container.syncEngine.refreshConversations() }
                    .onFailure { if (it is CancellationException) throw it }
                container.syncEngine.clearIfRead(cid)
            }
        }
    }

    private fun onMessageWake(container: AppContainer, cid: String) {
        ClientLog.pushReceived(cid)

        // `runBlocking` is correct here: the wakelock is held only for the duration of this
        // callback, so returning early would drop it mid-work. `withTimeoutOrNull` guarantees
        // something is posted before the budget expires, and the process is released as soon as
        // sync completes or fails.
        runBlocking {
            withTimeoutOrNull(WAKE_BUDGET) {
                // A push arriving on a signed-out or revoked device, OR one still owing the
                // disclosure, discards the payload and attempts no sync and no notification.
                if (!container.mayWake()) return@withTimeoutOrNull
                runCatching {
                    // Trigger (4): the process is awake and holding a wakelock anyway, so
                    // draining is free.
                    container.sender.onTrigger(OutboxEvent.PushReceived)
                    // A push for a conversation with no local record syncs it from the
                    // beginning; one for a conversation the user has left returns no messages
                    // and posts nothing.
                    container.syncEngine.syncConversation(cid)
                    container.sender.drainOnce(DRAIN_BUDGET)
                    container.syncEngine.syncOnce(SyncReason.Push)
                }.onFailure { if (it is CancellationException) throw it }
            }
            // A failed sync still posts whatever is locally known, and is updated in place
            // once a later sync succeeds.
            runCatching { container.notifier.postFor(cid) }
        }
    }

    /**
     * Re-register through the ordinary device path; a failed registration is a device that
     * silently never receives push.
     */
    override fun onNewToken(token: String) {
        val container = (applicationContext as? SkeinApplication)?.container ?: return
        runBlocking {
            withTimeoutOrNull(WAKE_BUDGET) {
                if (container.session.peek() == null && container.session.load() == null) return@withTimeoutOrNull
                runCatching { container.devices.syncPushToken(token, appVersion()) }
            }
        }
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

    /**
     * "A new device was linked" — the account-security notification.
     *
     * Its own channel rather than `NotificationChannels.DIRECT`, because a user who has
     * silenced "Messages" has said nothing about security alerts, and the whole value of this
     * notification is reaching the person whose account just gained a reader. Created lazily
     * here rather than in the shared channel list: adding a channel is safe by
     * `NotificationChannels`' own doctrine, and this one is platform-side because the event it
     * announces only exists on the push path.
     */
    private fun postLinkNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(SECURITY_CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(SECURITY_CHANNEL_ID, "Account security", NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        val pending = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            LINK_NOTIFICATION_ID,
            NotificationCompat.Builder(this, SECURITY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("New device linked")
                .setContentText("A new device can now read your conversations. Not you? Revoke it in Settings > Devices.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        val WAKE_BUDGET = 8.seconds
        val DRAIN_BUDGET = 3.seconds
        const val SECURITY_CHANNEL_ID = "security"
        const val LINK_NOTIFICATION_ID = 2
    }
}
