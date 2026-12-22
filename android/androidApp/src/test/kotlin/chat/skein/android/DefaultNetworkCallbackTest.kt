package chat.skein.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import chat.skein.platform.NetworkStatus
import chat.skein.platform.OFFLINE_GRACE_MS
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * The default network's callback reports each change as it comes: a loss is Offline here, and
 * `offlineAfterGrace` (OfflineGraceTest) decides whether it is going offline, since Android
 * reports the loss before it has chosen the next default.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DefaultNetworkCallbackTest {

    private val wifi = ShadowNetwork.newInstance(121)
    private val cellular = ShadowNetwork.newInstance(122)

    @Test
    fun `a loss and the next default are reported in the order they come`() {
        val seen = mutableListOf<NetworkStatus>()
        val callback = DefaultNetworkCallback { seen += it }
        callback.onLost(wifi)
        callback.onAvailable(cellular)
        assertEquals(listOf(NetworkStatus.Offline, NetworkStatus.Connected), seen)
    }

    private val manager get() = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)

    /**
     * The platform's first network status, or null when none comes within [ms] of subscribing.
     * The platform is built before the clock starts: under a loaded full run its construction
     * took longer than a fixed window, which then closed on nothing (a test flake, not the
     * app).
     */
    private fun firstStatus(ms: Long): NetworkStatus? {
        val platform = AndroidPlatform(RuntimeEnvironment.getApplication())
        return runBlocking { withTimeoutOrNull(ms) { platform.networkStatus.first() } }
    }

    @Test
    fun `an app started with no network says Offline`() {
        shadowOf(manager).setActiveNetworkInfo(null)
        assertEquals(NetworkStatus.Offline, firstStatus(OFFLINE_GRACE_MS + SLACK_MS))
    }

    @Test
    fun `the seed reads no network as Offline, validated as Validated, else Connected`() {
        assertEquals(NetworkStatus.Offline, networkStatusOf(null))
        val caps = ShadowNetworkCapabilities.newInstance()
        assertEquals(NetworkStatus.Connected, networkStatusOf(caps))
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertEquals(NetworkStatus.Validated, networkStatusOf(caps))
    }

    @Test
    fun `an app started on a validated network says so at once`() {
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(manager).setNetworkCapabilities(manager.activeNetwork, caps)
        assertEquals(NetworkStatus.Validated, firstStatus(SLACK_MS))
    }

    private companion object {
        /** Room for a loaded machine; without the seed nothing ever comes, so any wait fails. */
        const val SLACK_MS = 5_000L
    }
}
