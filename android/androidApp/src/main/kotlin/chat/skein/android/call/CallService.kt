package chat.skein.android.call

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import chat.skein.android.MainActivity
import chat.skein.android.SkeinApplication
import chat.skein.call.CallState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mirror: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = (application as SkeinApplication).container.callController

        when (intent?.action) {
            ACTION_ANSWER -> controller.answer()
            ACTION_DECLINE -> controller.decline()
            ACTION_HANG_UP -> controller.end()
        }

        if (mirror == null) {
            mirror = scope.launch {
                controller.state.collect { state ->
                    when (state) {
                        is CallState.Idle, is CallState.Ended -> {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }

                        else -> promote(
                            notificationFor(state),
                            video = when (state) {
                                is CallState.IncomingRinging -> state.video
                                is CallState.OutgoingRinging -> state.video
                                is CallState.Active -> state.video
                                else -> false
                            },
                        )
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mirror?.cancel()
        mirror = null
        super.onDestroy()
    }

    private fun promote(notification: Notification, video: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // The camera bit joins only when the call is video AND the permission is already
            // held. camera is a while-in-use FGS type: whether this process may take it right
            // now (TOP, visible activity, a notification-interaction grant...) is platform
            // policy evaluated at startForeground, and re-implementing that policy here would
            // drift. So: attempt the typed promote and DEGRADE to phoneCall-only on refusal — a
            // video offer landing in the background-grace window must ring, not crash the
            // callee. phoneCall alone is always legal (MANAGE_OWN_CALLS).
            val cameraHeld = checkSelfPermission(android.Manifest.permission.CAMERA) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val phoneCall = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            if (video && cameraHeld) {
                try {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        phoneCall or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
                    )
                    return
                } catch (_: SecurityException) {
                    // not while-in-use eligible — fall through to phoneCall-only
                }
            }
            startForeground(NOTIFICATION_ID, notification, phoneCall)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notificationFor(state: CallState): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)

        return when (state) {
            is CallState.IncomingRinging -> {
                val person = Person.Builder().setName(state.callerName.ifBlank { "Skein" }).setImportant(true).build()
                builder
                    .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, action(ACTION_DECLINE), action(ACTION_ANSWER)))
                    // CallStyle renders contentText as its secondary line; without it the
                    // system captions every ring "Incoming call" and a video ring is
                    // indistinguishable.
                    .setContentText(if (state.video) "Incoming video call" else "Incoming call")
                    .setFullScreenIntent(open, true)
                    .build()
            }

            is CallState.OutgoingRinging, is CallState.Active -> {
                val name = when (state) {
                    is CallState.OutgoingRinging -> state.peerName
                    is CallState.Active -> state.peerName
                    else -> ""
                }
                val person = Person.Builder().setName(name.ifBlank { "Skein" }).setImportant(true).build()
                // No contentText here, deliberately, and it is the same decision the incoming
                // branch makes in the opposite direction: an ongoing call has nothing to
                // distinguish, so leaving it unset lets CallStyle caption the line itself —
                // the platform's own wording above API 31, androidx's localised
                // `call_notification_ongoing_text` below it.
                builder.setStyle(NotificationCompat.CallStyle.forOngoingCall(person, action(ACTION_HANG_UP))).build()
            }

            else -> builder.build()
        }
    }

    private fun action(name: String): PendingIntent = PendingIntent.getService(
        this,
        name.hashCode(),
        Intent(this, CallService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * Idempotent, and no version guard: pre-26 has no channels at all, and both
     * `NotificationManagerCompat` and `NotificationChannelCompat` already know that — the
     * create is dropped there and the read reports null, which is exactly the answer "this
     * device has no channels" deserves.
     *
     * The existence check stays even though Android ignores a redefinition of an id it already
     * holds.
     */
    private fun ensureChannel() {
        val manager = NotificationManagerCompat.from(this)
        if (manager.getNotificationChannelCompat(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                    .setName("Calls")
                    .setDescription("Incoming and ongoing voice calls")
                    .build(),
            )
        }
    }

    companion object {
        const val CHANNEL_ID = "skein.calls"
        const val NOTIFICATION_ID = 4101
        const val ACTION_ANSWER = "chat.skein.call.ANSWER"
        const val ACTION_DECLINE = "chat.skein.call.DECLINE"
        const val ACTION_HANG_UP = "chat.skein.call.HANG_UP"

        /**
         * Idempotent: the service mirrors controller state; starting it twice is a no-op.
         *
         * `ContextCompat` rather than `Context.startForegroundService` because that method is
         * API 26 and this module is minSdk 24; below 26 it routes to `startService`, which is
         * the same thing on a platform that had no background-start restriction to be excepted
         * from.
         */
        fun ensureRunning(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, CallService::class.java))
        }
    }
}
