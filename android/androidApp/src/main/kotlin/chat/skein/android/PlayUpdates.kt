package chat.skein.android

import android.app.Activity
import android.content.Context
import chat.skein.platform.TrustedExcursions
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability

/**
 * Play's own update flow, for the half of the users Play installed.
 *
 * Play In-App Updates only works for an install PLAY PERFORMED. Skein also ships a
 * direct-download APK, and for that half `AppUpdateManager` reports nothing at all — not an
 * error, just permanently "no update available", because Play has no record of the install and
 * no business updating it.
 */
object PlayUpdates {

    /**
     * Whether Play installed this copy, which is the whole of what decides if Play may update
     * it.
     */
    fun installedByPlay(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        val installer = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(context.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(context.packageName)
        }
        installer == PLAY_STORE
    }.getOrDefault(false)

    /** Offer Play's update flow, if Play has one to offer. */
    fun offer(activity: Activity, immediate: Boolean, excursions: TrustedExcursions = TrustedExcursions()) {
        runCatching {
            val manager = AppUpdateManagerFactory.create(activity)
            manager.appUpdateInfo.addOnSuccessListener { info ->
                val type = if (immediate) AppUpdateType.IMMEDIATE else AppUpdateType.FLEXIBLE
                val offerable = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(type)

                if (offerable) {
                    // Play's flow is a trusted excursion for the app lock; nothing handles its
                    // result, so coming back to the app is what ends it.
                    runCatching {
                        excursions.around {
                            manager.startUpdateFlowForResult(info, activity, AppUpdateOptions.newBuilder(type).build(), REQUEST)
                        }
                    }
                }
            }
        }
    }

    /** The installer package name Play reports for anything it installed. */
    private const val PLAY_STORE = "com.android.vending"

    /**
     * The request code the update flow returns on.
     *
     * Nothing handles the result, deliberately. A cancelled or failed update leaves the app
     * exactly as it was — still below the floor, still showing the surface that says so — and
     * the next foreground offers again. Handling it would only let this file draw a second
     * message about a state the shared surface already describes.
     */
    private const val REQUEST = 4801
}
