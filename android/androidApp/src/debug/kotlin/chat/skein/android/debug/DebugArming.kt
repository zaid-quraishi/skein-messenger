package chat.skein.android.debug

import android.content.Context
import chat.skein.debug.HaltPoints

/**
 * Persisted one-shot arming for the [HaltPoints] fault injector.
 *
 * Debug source set only. Nothing here exists in a release build, because the whole `debug/`
 * tree is not merged into one.
 *
 * Four of the five halt points — `outbox_committed`, `ack_received`, `sync_batch_received`,
 * `sync_batch_committed` — are reached by the send that follows the arming broadcast, in the
 * same process. An in-memory hook is sufficient for those.
 */
object DebugArming {

    private const val PREFS = "skein-debug-arming"
    private const val KEY_POINT = "halt_point"

    /** Records [point] so it survives the process death it is about to cause. */
    fun arm(context: Context, point: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_POINT, point)
            .commit() // commit, not apply: the process may be halted before apply() flushes.
    }

    fun installIfArmed(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val point = prefs.getString(KEY_POINT, null) ?: return
        // Cleared BEFORE the hook is installed, so a halt at the very next checkpoint cannot
        // leave the arming behind and boot-loop the app.
        prefs.edit().remove(KEY_POINT).commit()
        HaltPoints.hook = hookFor(point)
    }

    fun hookFor(armedPoint: String): (String) -> Unit = { point ->
        if (point == armedPoint) Runtime.getRuntime().halt(0)
    }
}
