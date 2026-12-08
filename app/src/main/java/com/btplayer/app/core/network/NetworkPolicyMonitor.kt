package com.btplayer.app.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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

/** Use one application-owned scope so the active-default-network callback stays registered. */
class NetworkPolicyMonitor(context: Context, scope: CoroutineScope) {
    private val connectivity = requireNotNull(
        context.applicationContext.getSystemService(ConnectivityManager::class.java),
    )

    val state: StateFlow<NetworkPolicyState> = callbackFlow {
        var active: Network? = null
        var capabilities: NetworkCapabilities? = null
        var isAppBlocked = true
        val physicalNetworks = mutableMapOf<Network, NetworkCapabilities>()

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
            val wifi = connected && (defaultWifi || physicalNetworks.values.any {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            })
            val cellular = current.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                (vpn && !wifi && !current.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                    physicalNetworks.isNotEmpty() && physicalNetworks.values.all {
                        it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    })
            val unmeteredWifi = connected && defaultWifi &&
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

        // Some VPNs do not expose the transport of the underlying network on the default callback.
        val physicalCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    physicalNetworks[network] = caps
                } else {
                    physicalNetworks.remove(network)
                }
                publish()
            }

            override fun onLost(network: Network) {
                if (physicalNetworks.remove(network) != null) publish()
            }
        }
        val physicalRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivity.registerDefaultNetworkCallback(callback)
        connectivity.registerNetworkCallback(physicalRequest, physicalCallback)
        awaitClose {
            connectivity.unregisterNetworkCallback(physicalCallback)
            connectivity.unregisterNetworkCallback(callback)
        }
    }.buffer(Channel.CONFLATED).stateIn(scope, SharingStarted.Eagerly, NetworkPolicyState())
}
