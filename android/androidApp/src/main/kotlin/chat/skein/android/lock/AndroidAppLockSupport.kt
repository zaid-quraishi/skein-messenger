package chat.skein.android.lock

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import chat.skein.platform.AppLockMarker
import chat.skein.platform.MonotonicClock
import java.io.File

class AndroidMonotonicClock(private val application: Context) : MonotonicClock {
    override fun elapsedRealtimeMillis(): Long = SystemClock.elapsedRealtime()

    /**
     * `Settings.Global.BOOT_COUNT` exists on every API level from 24 up. A read that fails (a
     * device without the row, seen on some OEM images) answers 0 rather than throwing — a
     * boot(0) constant for the life of the process still lets the leak and the lockout run
     * correctly within one process; only the fail-closed-across-a-reboot behaviour degrades,
     * and degrading there is strictly safer than crashing `AppContainer.boot()`.
     */
    override fun bootCount(): Int = runCatching {
        Settings.Global.getInt(application.contentResolver, Settings.Global.BOOT_COUNT)
    }.getOrDefault(0)
}

/**
 * The real [AppLockMarker]: a zero-byte file in `filesDir`, read with `File.exists()` — no
 * main-thread SQLite open — by `MainActivity`'s `setKeepOnScreenCondition`.
 */
class FileAppLockMarker(application: Context) : AppLockMarker {
    private val file = File(application.filesDir, "app_lock_armed")

    override fun exists(): Boolean = file.exists()

    override fun write() {
        runCatching { if (!file.exists()) file.createNewFile() }
    }

    override fun remove() {
        runCatching { file.delete() }
    }
}
