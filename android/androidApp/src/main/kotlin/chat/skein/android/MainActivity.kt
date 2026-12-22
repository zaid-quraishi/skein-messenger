package chat.skein.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import chat.skein.LockState
import chat.skein.Route
import chat.skein.android.lock.AndroidAppLockBiometric
import chat.skein.android.lock.AndroidDeviceAuth
import chat.skein.android.media.AndroidMediaPlatform
import chat.skein.data.UpdateState
import chat.skein.platform.StartupPhase
import chat.skein.platform.TrustedExcursions
import chat.skein.platform.section
import chat.skein.ui.SkeinApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // The splash exists only to avoid a blank window during the theme→content transition;
        // holding it until data loads converts a fast start into a slow one that merely looks
        // deliberate.
        val splash = installSplashScreen()
        val container = (application as SkeinApplication).container
        val armed = container.platform.appLockMarker.exists()
        splash.setKeepOnScreenCondition { armed && container.route.value == Route.Loading }
        // System-bar icons follow the scheme (dark glyphs on linen, light on loom); without
        // this the platform default painted white icons over the light theme's status bar.
        enableEdgeToEdge()

        super.onCreate(savedInstanceState)
        val app = application as SkeinApplication
        val startup = app.container.platform.startup as AndroidStartupReporter

        startup.attach(this)

        (app.container.platform.media as AndroidMediaPlatform).pickers.attach(this)

        (app.container.platform.codeScanner as AndroidCodeScanner).attach(this)

        (app.container.platform.deviceAuth as AndroidDeviceAuth).attach(this)

        (app.container.platform.appLockBiometric as AndroidAppLockBiometric).attach(this)

        (app.container.platform.updates as AndroidAppUpdater).attach(this)

        (app.container.platform.window as AndroidWindowChrome).attach(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.CREATED) {
                    app.container.lockState.collect { state -> setRecentsScreenshotEnabled(state == LockState.Off) }
                }
            }
        }

        /*
         * Play’s own update flow, for the installs Play performed.
         *
         * Gated on the installer before anything else, because for a sideloaded copy
         * `AppUpdateManager` does not fail — it reports "no update available" forever, which is
         * indistinguishable from being current. The half of the users Play did not install are
         * served entirely by the shared surface `UpdateGate` draws.
         */
        if (PlayUpdates.installedByPlay(this)) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    val excursions = app.container.platform.excursions ?: TrustedExcursions()
                    app.container.updateState.collect { state ->
                        when (state) {
                            is UpdateState.Blocked -> PlayUpdates.offer(this@MainActivity, immediate = true, excursions)
                            is UpdateState.Available -> PlayUpdates.offer(this@MainActivity, immediate = false, excursions)
                            UpdateState.UpToDate, UpdateState.Unknown -> Unit
                        }
                    }
                }
            }
        }

        startup.section(StartupPhase.ACTIVITY_SET_CONTENT) {
            setContent {
                SkeinApp(
                    container = app.container,
                    deviceName = Build.MODEL ?: "Android",
                    deepLinks = app.deepLinks,
                    codeLinks = app.codeLinks,
                    userLinks = app.userLinks,
                    joinLinks = app.joinLinks,
                    fontFamily = SkeinFonts.manrope,
                    // Back on the lock screen leaves the app, as a lock screen's Back does,
                    // and never pops the stack beneath it.
                    onBackWhileLocked = { moveTaskToBack(true) },
                )
            }
        }

        // The first-frame section opens here and is closed by reportFullyDrawn(), so its
        // duration IS time-to-first-real-frame.
        startup.beginSection(StartupPhase.CHAT_LIST_FIRST_FRAME)

        /*
         * Safe from `onCreate`, and only because the four link surfaces are `LinkInbox`es: the
         * composition that routes a link does not exist yet — `setContent` has only scheduled
         * one — so a link that STARTED the process is offered into an empty room and waits
         * there until the first composition subscribes. With the `MutableSharedFlow`s this
         * replaced it was thrown away, and every cold-start link (a tapped notification
         * included) did nothing.
         */
        if (savedInstanceState == null) handleDeepLink(intent)

        // Requested after the first successful login, not on first launch: a permission prompt
        // shown before the user knows what the app is gets denied, and denial is sticky.
        lifecycleScope.launch {
            app.container.route.first { it is Route.ChatList }
            val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (shouldAskForNotifications(Build.VERSION.SDK_INT, granted, recreated = savedInstanceState != null)) {
                // The result is not needed: the notifier re-checks the grant every time it is
                // about to post, so there is nothing to hold on to here.
                ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_REQUEST,
                )
            }
        }
    }

    /**
     * `launchMode="singleTask"` plus this, so a tap while the app is open routes without
     * recreating the Activity.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    /**
     * The Android half only: pull the pieces off the `Uri` and hand them to [DeepLinks], which
     * owns the decision and is unit-tested for it.
     */
    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        val app = application as SkeinApplication
        when (val target = DeepLinks.resolve(data.scheme, data.host, data.pathSegments.orEmpty())) {
            is DeepLinks.Target.Conversation -> app.deepLinks.offer(target.conversationId)

            // Note what is NOT read: `data`'s path, query and fragment. A linking URL is
            // acknowledged and emptied — the user is taken to the linking surface and warned,
            // never into a confirmation and never with anything pre-filled.
            DeepLinks.Target.LinkWarning -> app.codeLinks.offer(Unit)

            is DeepLinks.Target.UserPreview -> app.userLinks.offer(target.username)

            is DeepLinks.Target.JoinInvite -> app.joinLinks.offer(target.code)

            null -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        (application as SkeinApplication).container.platform.excursions?.resumed()
    }

    override fun onDestroy() {
        val platform = (application as SkeinApplication).container.platform
        (platform.startup as AndroidStartupReporter).detach(this)
        (platform.media as AndroidMediaPlatform).pickers.detach(changingConfigurations = isChangingConfigurations)
        (platform.codeScanner as AndroidCodeScanner).detach()
        (platform.deviceAuth as AndroidDeviceAuth).detach()
        (platform.appLockBiometric as AndroidAppLockBiometric).detach()
        (platform.updates as AndroidAppUpdater).detach()
        (platform.window as AndroidWindowChrome).detach()
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_PERMISSION_REQUEST = 1001
    }
}

/**
 * Whether to ask for POST_NOTIFICATIONS now: from Android 13, when it is not held, and on a
 * fresh start only. A rotation or a theme change recreates the Activity, and asking again each
 * time started the system's permission screen for nothing.
 */
internal fun shouldAskForNotifications(sdk: Int, granted: Boolean, recreated: Boolean): Boolean =
    sdk >= Build.VERSION_CODES.TIRAMISU && !granted && !recreated
