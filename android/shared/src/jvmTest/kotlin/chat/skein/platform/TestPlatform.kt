package chat.skein.platform

import chat.skein.data.SessionStore
import chat.skein.net.SkeinApi
import chat.skein.net.SkeinEndpoints
import chat.skein.net.buildHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode

open class TestPlatform(
    var handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respondError(HttpStatusCode.NotImplemented) },
    /**
     * This fake install`s build number, defaulting to the same unknown every other
     * platform with no build metadata answers.
     *
     * A constructor parameter because the default is the branch `AppUpdate.decide` REFUSES to
     * act on: a test that could not choose a number would only ever exercise `Unknown`, and
     * the version gate would be covered by tests that could not fail if it stopped working.
     */
    override val appBuild: Long = UNKNOWN_BUILD_NUMBER,
) : Platform {
    private val delegate = JvmPlatform(engine = MockEngine { request -> handler(request) })

    /**
     * A real temp-directory implementation rather than [JvmPlatform]'s not-implemented stub,
     * so the outbox and repository tests stage, upload, download and sweep actual files.
     * Exposed at its concrete type so a test can read the bytes back.
     *
     * Held by the platform rather than by the container, which is what makes a simulated
     * process restart — a second [chat.skein.AppContainer] over this same platform — see the
     * same durable database and the same staged files while every in-memory object (the
     * `Sender`'s reducer state included) is rebuilt from nothing.
     */
    override val media: TestMediaPlatform = TestMediaPlatform()

    override var window: WindowChrome = NoWindowChrome

    override fun sqlDriver() = delegate.sqlDriver()

    override fun httpEngine() = delegate.httpEngine()

    override val deviceName: String = delegate.deviceName

    override val networkStatus = delegate.networkStatus

    override val outboxScheduler: JvmPlatform.RecordingScheduler = delegate.outboxScheduler

    override val clock: JvmPlatform.VirtualClock = delegate.clock

    override val monotonicClock: JvmPlatform.FakeMonotonicClock = delegate.monotonicClock

    /**
     * A real `javax.crypto` PBKDF2 — the hashing itself is exercised on the JVM, never
     * stubbed.
     */
    override val appLockHasher: JvmAppLockHasher = delegate.appLockHasher

    override val appLockMarker: InMemoryAppLockMarker = delegate.appLockMarker

    override val appLockBiometric: FakeAppLockBiometric = FakeAppLockBiometric()

    fun setNetworkStatus(status: NetworkStatus) = delegate.setNetworkStatus(status)

    /**
     * A real [SkeinApi], wired to this platform's mocked engine — "fake" in the sense that
     * matters to a test: no real socket, no real server, fully scriptable via [handler].
     */
    fun api(session: SessionStore, endpoints: SkeinEndpoints = SkeinEndpoints()): SkeinApi =
        SkeinApi(buildHttpClient(httpEngine(), session), endpoints)
}
