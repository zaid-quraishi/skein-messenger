package chat.skein.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import chat.skein.platform.AppUpdater
import chat.skein.platform.TrustedExcursions
import java.lang.ref.WeakReference

/**
 * Starting an update through this install's own channel. Attached and detached by
 * `MainActivity`, like `AndroidDeviceAuth`: Play's flow needs a started Activity.
 *
 * A Play install runs Play's flexible flow (Play also shows its own dialog, so the chat list's
 * prompt stays away); any other install opens the direct download address. Both are trusted
 * excursions for the app lock, so coming back does not relock.
 */
class AndroidAppUpdater(private val application: Context, private val excursions: TrustedExcursions) : AppUpdater {

    private var activity: WeakReference<Activity> = WeakReference(null)

    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    fun detach() {
        activity = WeakReference(null)
    }

    override val viaPlay: Boolean by lazy { PlayUpdates.installedByPlay(application) }

    override fun start(downloadUrl: String?) {
        val host = activity.get()
        if (viaPlay) {
            host?.let { PlayUpdates.offer(it, immediate = false, excursions) }
            return
        }
        val url = downloadUrl ?: return
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        runCatching {
            excursions.around {
                if (host != null) host.startActivity(intent) else application.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
