package chat.skein.android

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import chat.skein.platform.NetworkStatus

/**
 * The default network's callback, as [NetworkStatus]: validated, not merely available, since a
 * captive portal reports connectivity and answers every request with a login page.
 *
 * A loss is reported as it happens, and [chat.skein.platform.offlineAfterGrace] decides
 * whether it is going offline. Android reports the default network lost before it has chosen
 * the next one: with Wi-Fi turned off and cellular up, one emulator logged the loss with no
 * default left at that moment, then cellular available 80 to 230 ms later, 5 times of 5, so
 * asking for a remaining default at the loss never saw one.
 */
internal class DefaultNetworkCallback(private val emit: (NetworkStatus) -> Unit) : ConnectivityManager.NetworkCallback() {

    override fun onAvailable(network: Network) {
        emit(NetworkStatus.Connected)
    }

    override fun onLost(network: Network) {
        emit(NetworkStatus.Offline)
    }

    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        emit(networkStatusOf(caps))
    }
}

/**
 * A network's status from its capabilities: none, or no network, is Offline; validated is
 * Validated; anything else is Connected.
 */
internal fun networkStatusOf(caps: NetworkCapabilities?): NetworkStatus = when {
    caps == null -> NetworkStatus.Offline
    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> NetworkStatus.Validated
    else -> NetworkStatus.Connected
}
