package chat.skein.android

import android.app.Activity
import android.os.Trace
import chat.skein.platform.StartupReporter
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

class AndroidStartupReporter : StartupReporter {

    private var activity: WeakReference<Activity> = WeakReference(null)
    private val reported = AtomicBoolean(false)

    fun attach(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    fun detach(activity: Activity) {
        if (this.activity.get() === activity) {
            this.activity = WeakReference(null)
        }
    }

    /**
     * Idempotent. Compose recomposes, configuration changes happen, and the platform call is
     * only meaningful the first time -- a second one is ignored by the framework but would
     * make the trace read as if startup happened twice.
     */
    override fun reportFullyDrawn() {
        if (!reported.compareAndSet(false, true)) return

        endSection(chat.skein.platform.StartupPhase.CHAT_LIST_FIRST_FRAME)
        activity.get()?.reportFullyDrawn()
    }

    override fun beginSection(name: String) {
        Trace.beginSection(name)
    }

    override fun endSection(name: String) {
        Trace.endSection()
    }
}
