package chat.skein.android.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import chat.skein.AppContainer
import chat.skein.android.SkeinApplication
import chat.skein.debug.ClockOffset
import chat.skein.debug.HaltPoints
import chat.skein.debug.NetworkFaults
import kotlinx.coroutines.launch

class DebugHookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as SkeinApplication).container
        when (intent.action) {
            ACTION_SEND -> {
                val cid = intent.getStringExtra(EXTRA_CID) ?: return
                val body = intent.getStringExtra(EXTRA_BODY) ?: return
                val parent = intent.getStringExtra(EXTRA_PARENT)
                val scheduledAt =
                    if (intent.hasExtra(EXTRA_SCHEDULED_AT)) intent.getLongExtra(EXTRA_SCHEDULED_AT, 0L) else null
                // The only action that does real IO, so the only one that needs goAsync():
                // onReceive otherwise must return to the main thread at once.
                val pending = goAsync()
                container.appScope.launch {
                    runCatching {
                        // One `if`, on a value the caller already holds — `Sender`'s MSG_SEND
                        // arm branches on the same value the same way, and neither sniffs the
                        // shape of anything to decide.
                        if (scheduledAt == null) {
                            container.messages.send(cid, body, parent)
                        } else {
                            container.messages.schedule(cid, body, parent, scheduledAt)
                        }
                    }
                        .onFailure {
                            android.util.Log.w(
                                TAG,
                                "SEND failed cid=$cid parent=$parent scheduled_at=$scheduledAt: " +
                                    "${it::class.simpleName}: ${it.message}",
                                it,
                            )
                        }
                    pending.finish()
                }
            }

            ACTION_SEND_MEDIA -> sendMedia(context, container, intent)

            ACTION_FETCH_MEDIA -> fetchMedia(container, intent)

            ACTION_REACT -> react(container, intent)

            ACTION_SET_FOLDER -> setFolder(container, intent)

            ACTION_SET_ARCHIVED -> setArchived(container, intent)

            ACTION_CANCEL_SCHEDULED -> cancelScheduled(container, intent)

            ACTION_FORWARD -> forward(container, intent)

            ACTION_DROP_IN -> NetworkFaults.dropNextInbound(intent.getIntExtra(EXTRA_COUNT, 0))

            ACTION_FAIL_OUT -> NetworkFaults.failNextOutbound(intent.getIntExtra(EXTRA_COUNT, 0))

            ACTION_HALT_AT -> {
                val armedPoint = intent.getStringExtra(EXTRA_POINT) ?: return
                /*
                 * Persisted, so the arming outlives the process it is about to kill.
                 *
                 * `rendered` is only reached by a COLD-START composition, so arming it requires
                 * a restart — and an in-memory arm is discarded by exactly that restart.
                 */
                DebugArming.arm(context, armedPoint)
                HaltPoints.hook = DebugArming.hookFor(armedPoint)
            }

            ACTION_CLOCK_OFFSET -> ClockOffset.set(intent.getLongExtra(EXTRA_MS, 0L))
        }
    }

    private fun sendMedia(context: Context, container: AppContainer, intent: Intent) {
        val cid = intent.getStringExtra(EXTRA_CID) ?: return
        val path = intent.getStringExtra(EXTRA_PATH) ?: return
        val kind = intent.getStringExtra(EXTRA_KIND) ?: return
        val caption = intent.getStringExtra(EXTRA_CAPTION)
        val durationMs = if (intent.hasExtra(EXTRA_DURATION_MS)) intent.getLongExtra(EXTRA_DURATION_MS, 0L) else null
        val resolver = context.contentResolver
        val pending = goAsync()
        container.appScope.launch {
            runCatching {
                val staged = DebugMediaStager.stage(resolver, container.platform.media, path, kind, durationMs)
                container.messages.sendMedia(cid, staged, caption)
            }.onFailure {
                // Same rule as SEND: a swallowed failure is indistinguishable from a broadcast
                // that never arrived, and this line is the only evidence.
                android.util.Log.w(
                    TAG,
                    "SEND_MEDIA failed cid=$cid path=$path kind=$kind: ${it::class.simpleName}: ${it.message}",
                    it,
                )
            }
            pending.finish()
        }
    }

    private fun fetchMedia(container: AppContainer, intent: Intent) {
        val localId = intent.getStringExtra(EXTRA_LOCAL_ID) ?: return
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.attachments.download(localId) }
                .onSuccess { android.util.Log.i(TAG, "FETCH_MEDIA local_id=$localId -> $it") }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "FETCH_MEDIA failed local_id=$localId: ${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private fun react(container: AppContainer, intent: Intent) {
        val localId = intent.getStringExtra(EXTRA_LOCAL_ID) ?: return
        val emoji = intent.getStringExtra(EXTRA_EMOJI)
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.messages.react(localId, emoji) }
                .onSuccess { android.util.Log.i(TAG, "REACT local_id=$localId emoji=$emoji -> queued=$it") }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "REACT failed local_id=$localId emoji=$emoji: ${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private fun setFolder(container: AppContainer, intent: Intent) {
        val cid = intent.getStringExtra(EXTRA_CID) ?: return
        val folderId = intent.getStringExtra(EXTRA_FOLDER_ID)
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.conversations.setFolder(cid, folderId) }
                .onSuccess { android.util.Log.i(TAG, "SET_FOLDER cid=$cid folder_id=$folderId -> queued=$it") }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "SET_FOLDER failed cid=$cid folder_id=$folderId: ${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private fun setArchived(container: AppContainer, intent: Intent) {
        val cid = intent.getStringExtra(EXTRA_CID) ?: return
        if (!intent.hasExtra(EXTRA_ARCHIVED)) return
        val archived = intent.getBooleanExtra(EXTRA_ARCHIVED, false)
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.conversations.setArchived(cid, archived) }
                .onSuccess { android.util.Log.i(TAG, "SET_ARCHIVED cid=$cid archived=$archived -> queued=$it") }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "SET_ARCHIVED failed cid=$cid archived=$archived: ${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private fun cancelScheduled(container: AppContainer, intent: Intent) {
        val localId = intent.getStringExtra(EXTRA_LOCAL_ID) ?: return
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.messages.cancelScheduled(localId) }
                .onSuccess { android.util.Log.i(TAG, "CANCEL_SCHEDULED local_id=$localId -> cancelled=$it") }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "CANCEL_SCHEDULED failed local_id=$localId: ${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private fun forward(container: AppContainer, intent: Intent) {
        val localId = intent.getStringExtra(EXTRA_LOCAL_ID) ?: return
        val toCids = intent.getStringArrayExtra(EXTRA_TO_CIDS) ?: return
        val pending = goAsync()
        container.appScope.launch {
            runCatching { container.messages.forward(localId, toCids.toList()) }
                .onSuccess {
                    android.util.Log.i(
                        TAG,
                        "FORWARD local_id=$localId to_cids=${toCids.joinToString(",")} -> " +
                            "forwarded=${it.size} client_ids=${it.joinToString(",")}",
                    )
                }
                .onFailure {
                    android.util.Log.w(
                        TAG,
                        "FORWARD failed local_id=$localId to_cids=${toCids.joinToString(",")}: " +
                            "${it::class.simpleName}: ${it.message}",
                        it,
                    )
                }
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "SkeinDebugHook"

        const val ACTION_SEND = "chat.skein.debug.SEND"
        const val ACTION_SEND_MEDIA = "chat.skein.debug.SEND_MEDIA"
        const val ACTION_FETCH_MEDIA = "chat.skein.debug.FETCH_MEDIA"
        const val ACTION_DROP_IN = "chat.skein.debug.DROP_IN"
        const val ACTION_FAIL_OUT = "chat.skein.debug.FAIL_OUT"
        const val ACTION_HALT_AT = "chat.skein.debug.HALT_AT"
        const val ACTION_CLOCK_OFFSET = "chat.skein.debug.CLOCK_OFFSET"
        const val ACTION_REACT = "chat.skein.debug.REACT"
        const val ACTION_SET_FOLDER = "chat.skein.debug.SET_FOLDER"
        const val ACTION_SET_ARCHIVED = "chat.skein.debug.SET_ARCHIVED"
        const val ACTION_CANCEL_SCHEDULED = "chat.skein.debug.CANCEL_SCHEDULED"
        const val ACTION_FORWARD = "chat.skein.debug.FORWARD"

        const val EXTRA_CID = "cid"
        const val EXTRA_BODY = "body"
        const val EXTRA_PARENT = "parent"
        const val EXTRA_EMOJI = "emoji"
        const val EXTRA_COUNT = "count"
        const val EXTRA_POINT = "point"
        const val EXTRA_MS = "ms"
        const val EXTRA_PATH = "path"
        const val EXTRA_KIND = "kind"
        const val EXTRA_CAPTION = "caption"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_LOCAL_ID = "local_id"
        const val EXTRA_FOLDER_ID = "folder_id"
        const val EXTRA_ARCHIVED = "archived"
        const val EXTRA_SCHEDULED_AT = "scheduled_at"
        const val EXTRA_TO_CIDS = "to_cids"
    }
}
