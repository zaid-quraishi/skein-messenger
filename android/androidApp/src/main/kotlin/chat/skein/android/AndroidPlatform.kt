package chat.skein.android

import android.app.Application
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import chat.skein.android.lock.AndroidAppLockBiometric
import chat.skein.android.lock.AndroidAppLockHasher
import chat.skein.android.lock.AndroidDeviceAuth
import chat.skein.android.lock.AndroidMonotonicClock
import chat.skein.android.lock.FileAppLockMarker
import chat.skein.android.media.AndroidMediaPlatform
import chat.skein.android.work.WorkManagerOutboxScheduler
import chat.skein.db.SkeinDb
import chat.skein.debug.withDebugOffset
import chat.skein.platform.Clock
import chat.skein.platform.MediaPlatform
import chat.skein.platform.NetworkStatus
import chat.skein.platform.OutboxScheduler
import chat.skein.platform.Platform
import chat.skein.platform.TrustedExcursions
import chat.skein.platform.offlineAfterGrace
import com.osmerion.android.database.sqlite.OsmerionSQLiteOpenHelperFactory
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

class AndroidPlatform(private val application: Application) : Platform {

    override val excursions: TrustedExcursions = TrustedExcursions()

    /**
     * Bundled SQLite, not the OEM system library. At `minSdk 24` the framework SQLite predates
     * UPSERT (`ON CONFLICT … DO UPDATE`, needs ≥ 3.24 = API 30), which the entire merge model
     * is built on; expression indexes need ≥ 3.9 (exactly API 24, zero headroom); FTS5 varies
     * by OEM.
     */
    private val driver: SqlDriver by lazy {
        AndroidSqliteDriver(
            schema = SkeinDb.Schema,
            context = application,
            name = "skein.db",
            factory = OsmerionSQLiteOpenHelperFactory(),
            callback = object : AndroidSqliteDriver.Callback(SkeinDb.Schema) {
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    super.onConfigure(db)
                    db.setForeignKeyConstraintsEnabled(false)
                }

                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    /*
                     * A PRAGMA that RETURNS A row must go through query(), not execSQL().
                     * execSQL throws on any statement producing a result set:
                     *
                     * SQLiteException: Queries can be performed using SQLiteDatabase query or
                     * rawQuery methods only.
                     */
                    db.query("PRAGMA journal_mode = WAL").use { it.moveToFirst() }
                    db.execSQL("PRAGMA synchronous = NORMAL")
                    db.execSQL("PRAGMA foreign_keys = OFF")
                    db.query("PRAGMA busy_timeout = 3000").use { it.moveToFirst() }
                    db.query("SELECT sqlite_version()").use { cursor ->
                        if (cursor.moveToFirst()) {
                            val version = cursor.getString(0)
                            val parts = version.split('.').mapNotNull(String::toIntOrNull)
                            val major = parts.getOrElse(0) { 0 }
                            val minor = parts.getOrElse(1) { 0 }
                            check(major > 3 || (major == 3 && minor >= MIN_SQLITE_MINOR)) {
                                "SQLite $version is below 3.24 — UPSERT is unavailable and every merge path depends on it."
                            }
                        }
                    }
                }
            },
        )
    }

    override fun sqlDriver(): SqlDriver = driver

    override fun httpEngine(): HttpClientEngine = OkHttp.create()

    override val deviceName: String = Build.MODEL ?: "Android"

    /**
     * The manifest's `versionName`, read once and defensively.
     *
     * `getPackageInfo` on the application's own package cannot realistically fail, but it is a
     * declared-throwing PackageManager call and this value exists only to decorate a settings
     * row and a support report — so a failure answers the interface's own `"unknown"` rather
     * than taking down the Help screen. Same shape as `SkeinApplication.appVersion()`, which
     * reads it for the push-token registration.
     */
    override val appVersion: String = runCatching {
        application.packageManager.getPackageInfo(application.packageName, 0).versionName
    }.getOrNull() ?: super.appVersion

    /** The platform release ("14", "15"), which is what a triage reader actually wants. */
    override val osVersion: String = Build.VERSION.RELEASE ?: super.osVersion

    /**
     * The installed package version CODE, read the same defensive way as
     * [appVersion].
     *
     * `PackageInfoCompat.getLongVersionCode` rather than the deprecated `versionCode` field,
     * and rather than `BuildConfig.VERSION_CODE`, for a reason worth the extra import:
     * BuildConfig is what this APK was COMPILED with, and PackageManager is what is actually
     * INSTALLED. They agree in every ordinary case and disagree in exactly the one that matters
     * here - an install that a newer build has replaced underneath a running process - so the
     * honest source is the one the system will act on.
     */
    override val appBuild: Long = runCatching {
        PackageInfoCompat.getLongVersionCode(
            application.packageManager.getPackageInfo(application.packageName, 0),
        )
    }.getOrNull() ?: super.appBuild

    /**
     * `NET_CAPABILITY_VALIDATED`, not merely `onAvailable` — a captive portal reports
     * connectivity and answers every request with a login page.
     */
    override val networkStatus: Flow<NetworkStatus> = callbackFlow {
        val manager = application.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            trySend(NetworkStatus.Validated)
            awaitClose { }
            return@callbackFlow
        }
        val callback = DefaultNetworkCallback { trySend(it) }
        // The default network, not every network with internet: losing a background network
        // (Wi-Fi going while cellular carries the app) is not going offline, and an Offline now
        // ends the socket's session at once.
        manager.registerDefaultNetworkCallback(callback)
        trySend(networkStatusOf(manager.activeNetwork?.let(manager::getNetworkCapabilities)))
        awaitClose { runCatching { manager.unregisterNetworkCallback(callback) } }
    }.offlineAfterGrace().distinctUntilChanged()

    override val outboxScheduler: OutboxScheduler = WorkManagerOutboxScheduler(application)

    override val media: MediaPlatform by lazy { AndroidMediaPlatform(application, excursions) }

    private val androidCallMedia by lazy { chat.skein.android.call.AndroidCallMedia(application) }

    override val callMedia: chat.skein.call.CallMediaPlatform get() = androidCallMedia

    override val callVideo: chat.skein.call.CallVideoUi get() = androidCallMedia

    override val emojiPicker: AndroidEmojiPickerUi get() = AndroidEmojiPickerUi

    override val window: AndroidWindowChrome = AndroidWindowChrome()

    /**
     * Routed through [ClockOffset][chat.skein.debug.ClockOffset] so the `CLOCK_OFFSET` debug
     * broadcast can skew every reader of "now" — the outbox, the sync engine,
     * `local_created_at` — without touching the device's real system clock, which would need
     * root. A no-op in every build where nothing ever calls `ClockOffset.set`.
     */
    override val clock: Clock = Clock { System.currentTimeMillis() }.withDebugOffset()

    override val startup: AndroidStartupReporter = AndroidStartupReporter()

    override val codeScanner: AndroidCodeScanner = AndroidCodeScanner(excursions)

    /**
     * Chat lock. Application-scoped for [codeScanner]'s reason and with its lifetime:
     * MainActivity attaches and detaches itself, and `BiometricManager` is only touched when
     * something asks whether the device can authenticate.
     */
    override val deviceAuth: AndroidDeviceAuth = AndroidDeviceAuth(application, excursions)

    override val updates: AndroidAppUpdater = AndroidAppUpdater(application, excursions)

    override val qr: AndroidQrEncoder = AndroidQrEncoder()

    override val appLockHasher: AndroidAppLockHasher = AndroidAppLockHasher()

    override val appLockBiometric: AndroidAppLockBiometric = AndroidAppLockBiometric(application, excursions)

    override val monotonicClock: AndroidMonotonicClock = AndroidMonotonicClock(application)

    override val appLockMarker: FileAppLockMarker = FileAppLockMarker(application)

    private companion object {
        const val MIN_SQLITE_MINOR = 24
    }
}
