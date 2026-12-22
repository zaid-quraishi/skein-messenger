package chat.skein.platform

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.skein.db.SkeinDb
import chat.skein.db.applySkeinPragmas
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The headless [Platform]. Its whole reason to exist is that the spine — outbox, sync,
 * transport, SQL — can be exercised on a plain JVM in about two seconds rather than on an
 * emulator.
 */
class JvmPlatform(
    private val engine: HttpClientEngine = CIO.create(),
    private val jdbcUrl: String = JdbcSqliteDriver.IN_MEMORY,
    override val deviceName: String = "jvm",
) : Platform {

    /** A controllable virtual clock: tests advance time instead of sleeping. */
    class VirtualClock(private var millis: Long = 1_700_000_000_000L) : Clock {
        override fun nowMillis(): Long = millis

        fun advanceBy(delta: Long) {
            millis += delta
        }

        fun setTo(value: Long) {
            millis = value
        }
    }

    /** Records what the scheduler was asked to do, so a test can assert on it. */
    class RecordingScheduler : OutboxScheduler {
        var scheduled: Boolean = false
            private set
        var ensureCalls: Int = 0
            private set
        var cancelCalls: Int = 0
            private set

        override fun ensureScheduled() {
            scheduled = true
            ensureCalls += 1
        }

        override fun cancel() {
            scheduled = false
            cancelCalls += 1
        }
    }

    override val clock: VirtualClock = VirtualClock()

    override val outboxScheduler: RecordingScheduler = RecordingScheduler()

    /**
     * A settable [MonotonicClock]: elapsed-realtime and the boot count move only when a test
     * moves them, in [VirtualClock]'s exact shape — so the lockout and relock tests advance
     * time and simulate a reboot instead of sleeping or needing a real device.
     */
    class FakeMonotonicClock(private var elapsed: Long = 0L, private var boot: Int = 1) : MonotonicClock {
        override fun elapsedRealtimeMillis(): Long = elapsed

        override fun bootCount(): Int = boot

        fun advanceBy(deltaMillis: Long) {
            elapsed += deltaMillis
        }

        /**
         * Simulates a reboot: elapsed-realtime restarts from zero and the boot count moves on
         * — the one thing a real reboot does that moving the wall clock back can never fake.
         */
        fun reboot() {
            boot += 1
            elapsed = 0L
        }

        /**
         * A reboot on a phone whose `BOOT_COUNT` cannot be read, so it reports the same count
         * every boot (`AndroidMonotonicClock`'s fallback): only elapsed-realtime restarts.
         */
        fun rebootWithoutCount() {
            elapsed = 0L
        }
    }

    override val monotonicClock: FakeMonotonicClock = FakeMonotonicClock()

    /**
     * A real `javax.crypto` KDF — see [JvmAppLockHasher]'s own docblock for why this is not a
     * stub.
     */
    override val appLockHasher: JvmAppLockHasher = JvmAppLockHasher()

    override val appLockMarker: InMemoryAppLockMarker = InMemoryAppLockMarker()

    private val _networkStatus = MutableStateFlow<NetworkStatus>(NetworkStatus.Validated)

    override val networkStatus: Flow<NetworkStatus> = _networkStatus.asStateFlow()

    fun setNetworkStatus(status: NetworkStatus) {
        _networkStatus.value = status
    }

    private val driver: SqlDriver by lazy {
        JdbcSqliteDriver(jdbcUrl).also {
            SkeinDb.Schema.create(it)
            it.applySkeinPragmas()
        }
    }

    override fun sqlDriver(): SqlDriver = driver

    override fun httpEngine(): HttpClientEngine = engine

    override val media: MediaPlatform = NotImplementedMediaPlatform
}
