package chat.skein.android

import android.app.Activity
import android.view.WindowManager
import androidx.core.view.WindowCompat
import chat.skein.platform.WindowChrome
import java.lang.ref.WeakReference

class AndroidWindowChrome : WindowChrome {
    private var activity: WeakReference<Activity>? = null
    private var saved: Pair<Boolean, Boolean>? = null

    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    fun detach() {
        activity = null
        saved = null
    }

    override fun keepScreenOn(on: Boolean) {
        val window = activity?.get()?.window ?: return
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) window.addFlags(flag) else window.clearFlags(flag)
    }

    override fun setDarkSurround(dark: Boolean) {
        val window = activity?.get()?.window ?: return
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (dark) {
            if (saved == null) saved = bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
        } else {
            val (status, navigation) = saved ?: return
            bars.isAppearanceLightStatusBars = status
            bars.isAppearanceLightNavigationBars = navigation
            saved = null
        }
    }
}
