package com.btplayer.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.stateIn

data class NetworkPolicyState(
    val isConnected: Boolean = false,
    val isUnmeteredWifi: Boolean = false,
    val isCellular: Boolean = false,
    val isVpn: Boolean = false,
    val hasWifi: Boolean = isUnmeteredWifi,
    val activeNetwork: Network? = null,
)

// Other validated Wi-Fi networks say nothing about the route used by the default sockets.
internal fun usesDefaultWifi(connected: Boolean, wifi: Boolean, cellular: Boolean) =
    connected && wifi && !cellular

/** Use one application-owned scope so the active-default-network callback stays registered. */
class NetworkPolicyMonitor(context: Context, scope: CoroutineScope) {
    private val connectivity = requireNotNull(
        context.applicationContext.getSystemService(ConnectivityManager::class.java),
    )

    // Require positive VPN identification. A missing NOT_VPN flag alone is insufficient.
    internal fun activeSourceVpn(): Network? {
        val active = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(active) ?: return null
        return active.takeIf { capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
    }

    val state: StateFlow<NetworkPolicyState> = callbackFlow {
        var active: Network? = null
        var capabilities: NetworkCapabilities? = null
        var isAppBlocked = true

        fun publish() {
            val current = capabilities
            if (current == null) {
                trySend(NetworkPolicyState())
                return
            }
            val vpn = current.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !current.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            val connected = !isAppBlocked && current.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                current.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val defaultWifi = current.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val cellular = current.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val wifi = usesDefaultWifi(connected, defaultWifi, cellular)
            val unmeteredWifi = wifi &&
                current.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            trySend(NetworkPolicyState(connected, unmeteredWifi, cellular, vpn, wifi, active))
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (active != network) {
                    active = network
                    capabilities = null
                    isAppBlocked = true
                    publish()
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (active != network) return
                capabilities = networkCapabilities
                publish()
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (active != network) return
                isAppBlocked = blocked
                publish()
            }

            override fun onLost(network: Network) {
                if (active == network) {
                    active = null
                    capabilities = null
                    isAppBlocked = true
                    publish()
                }
            }
        }

        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose {
            connectivity.unregisterNetworkCallback(callback)
        }
    }.buffer(Channel.CONFLATED).stateIn(scope, SharingStarted.Eagerly, NetworkPolicyState())
}
