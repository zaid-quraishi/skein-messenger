package chat.skein.android

import android.app.Application
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import chat.skein.AppContainer
import chat.skein.ClientLog
import chat.skein.android.push.AndroidNotifier
import chat.skein.net.SkeinEndpoints
import chat.skein.platform.StartupPhase
import chat.skein.ui.LinkInbox
import com.google.android.gms.tasks.Task
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * `onCreate` is on the critical path for the two-second cold-start budget, so it performs zero
 * I/O: the container's fields are all `by lazy`, and `boot()` is launched on the IO dispatcher
 * and not awaited.
 */
class SkeinApplication : Application() {

    val container: AppContainer by lazy {
        AppContainer(
            platform = AndroidPlatform(this),
            endpoints = SkeinEndpoints(
                baseUrl = BuildConfigDefaults.BASE_URL,
                wsScheme = BuildConfigDefaults.WS_SCHEME,
                wsHost = BuildConfigDefaults.WS_HOST,
                wsPort = BuildConfigDefaults.WS_PORT,
                appKey = BuildConfigDefaults.APP_KEY,
            ),
        )
    }

    /**
     * Deep links, whether they arrived into a running process or started it.
     *
     * A [LinkInbox] and not a `MutableSharedFlow`, and that is a bug fix rather than a
     * refactor: `MainActivity` publishes from `onCreate`, before the composition that collects
     * exists, and a shared flow with `replay = 0` and no subscribers throws its value away. A
     * notification tapped while the app was killed therefore opened the chat list instead of
     * the conversation.
     */
    val deepLinks = LinkInbox<String>()

    /**
     * Links that tried to start device linking.
     *
     * `Unit` and not the code the link carried — the code is dropped by
     * [DeepLinks.Target.LinkWarning] before it reaches this inbox, so there is no value here
     * for any later edit to pre-fill a confirmation from. Separate from [deepLinks] rather
     * than a sealed type over one channel, because the two carry different things and the
     * whole point of this one is that it carries nothing.
     */
    val codeLinks = LinkInbox<Unit>()

    /**
     * A handle a link asked to show — `skein://u/{h}`, or the verified
     * `https://{webHost}/app/u/{h}`.
     *
     * A `String` and not a `Unit`, which is [codeLinks]' exact inverse and is the distinction
     * the two inboxes exist to make: a handle is a public name whose worst outcome is a
     * preview of somebody's profile, so carrying it IS the point; a pairing code's worst
     * outcome is a stranger reading every message, so carrying it is unthinkable. The value is
     * validated by `ProfileLinks.isUsername` before it is offered, so nothing downstream
     * re-checks it.
     */
    val userLinks = LinkInbox<String>()

    /**
     * An invite code a link carried — `https://{webHost}/app/join/{code}`.
     *
     * Separate from [userLinks] rather than a sealed type over one channel, following
     * [codeLinks]' own note: the two land on different surfaces and mean different things. It
     * ends in the join dialog's field with the two-step preview intact — the group is named
     * before anything is joined, and Join is still a deliberate tap.
     */
    val joinLinks = LinkInbox<String>()

    override fun attachBaseContext(base: android.content.Context?) {
        super.attachBaseContext(base)
        ClientLog.sink = { tag, line -> Log.i(tag, line) }
    }

    override fun onCreate() {
        super.onCreate()

        val startup = container.platform.startup
        startup.beginSection(StartupPhase.APP_ON_CREATE)

        container.notifier = AndroidNotifier(this, container)

        // Not awaited. The chat list becomes interactive — with pending messages rendered from
        // the local store — before any connection is attempted.
        startup.endSection(StartupPhase.APP_ON_CREATE)

        container.appScope.launch(Dispatchers.IO) {
            runCatching { container.boot() }
                .onFailure {
                    if (it is CancellationException) throw it
                    /*
                     * boot() is deliberately non-fatal -- a cold start with no network must
                     * still reach an interactive chat list from the local store. But
                     * swallowing the throwable silently made a failed boot indistinguishable
                     * from a boot that never ran: no socket, no sync, and nothing anywhere to
                     * say why. Logging it costs nothing and does not change the recovery.
                     */
                    Log.w("SkeinBoot", "boot() failed: ${it::class.simpleName}: ${it.message}", it)
                }
            // Token lifecycle: compare the live FCM token against the last
            // successfully-registered value on every cold start, and re-register
            // unconditionally once per app version to recover from a server-side UNREGISTERED
            // clearing.
            runCatching {
                if (container.session.peek() != null) {
                    val token = FirebaseMessaging.getInstance().token.await()
                    container.devices.syncPushToken(token, appVersion())
                }
            }.onFailure { if (it is CancellationException) throw it }
        }

        container.appScope.launch {
            container.callController.state.collect { state ->
                when (state) {
                    is chat.skein.call.CallState.IncomingRinging,
                    is chat.skein.call.CallState.OutgoingRinging,
                    is chat.skein.call.CallState.Active,
                    -> chat.skein.android.call.CallService.ensureRunning(this@SkeinApplication)

                    else -> Unit // the service observes the same flow and stops itself
                }
            }
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = container.onForegrounded()

                override fun onStop(owner: LifecycleOwner) = container.onBackgrounded()
            },
        )
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")
}

/**
 * One suspending bridge for Play Services `Task`, rather than a whole coroutines-play-services
 * dependency.
 */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        val error = task.exception
        if (error != null) continuation.resumeWithException(error) else continuation.resume(task.result)
    }
}

object BuildConfigDefaults {
    val BASE_URL: String = BuildConfig.API_BASE_URL
    val WS_SCHEME: String = BuildConfig.WS_SCHEME
    val WS_HOST: String = BuildConfig.WS_HOST
    val WS_PORT: Int = BuildConfig.WS_PORT
    val APP_KEY: String = BuildConfig.APP_KEY
}
