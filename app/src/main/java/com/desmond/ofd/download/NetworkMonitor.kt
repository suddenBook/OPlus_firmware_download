package com.desmond.ofd.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** The connection new requests of this app would use. */
data class NetworkState(
    val connected: Boolean,
    /** Whether data costs money there, as on mobile data or a phone's hotspot. */
    val metered: Boolean = false,
    /**
     * Whether Android has found the internet behind it and knows of no interruption. Some networks
     * work without that, so it only tells how to understand it when nothing arrives.
     */
    val validated: Boolean = connected,
) {
    /** Known to cost nothing and to work. A VPN with nothing below it does not look metered either, but leads nowhere. */
    val isFree get() = connected && !metered && validated
}

/** Reports the state now, and every change after that. */
internal fun networkStates(context: Context): Flow<NetworkState> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    // All calls come from the main thread, one after the other.
    val handler = Handler(Looper.getMainLooper())
    var own: NetworkCapabilities? = null
    var isBlocked: Boolean? = null
    var carrier: NetworkCapabilities? = null

    fun report() {
        // Android introduces a new network in several calls. The one about blocking always comes last.
        val blocked = isBlocked ?: return
        trySend(networkState(own.takeUnless { blocked }, carrier))
    }

    val carrierCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            carrier = networkCapabilities
            report()
        }

        override fun onLost(network: Network) {
            carrier = null
            report()
        }
    }
    val ownCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            isBlocked = null
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            own = networkCapabilities
            report()
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            isBlocked = blocked
            report()
        }

        override fun onLost(network: Network) {
            own = null
            report()
        }
    }
    // Such a request leaves out VPNs, so it finds the network below one. It comes first, to be known when it is needed.
    val withInternet = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
    manager.registerBestMatchingNetworkCallback(withInternet, carrierCallback, handler)
    manager.registerDefaultNetworkCallback(ownCallback, handler)
    // Without any network Android calls nothing. In all other cases it knows more than can be asked for here.
    if (manager.activeNetwork == null) trySend(NetworkState(connected = false))
    awaitClose {
        manager.unregisterNetworkCallback(ownCallback)
        manager.unregisterNetworkCallback(carrierCallback)
    }
}.conflate().distinctUntilChanged()

private fun networkState(own: NetworkCapabilities?, carrier: NetworkCapabilities?): NetworkState {
    if (own == null || !own.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
        return NetworkState(connected = false)
    }
    // Android calls a VPN metered unless its app objects, and valid wherever it leads. What carries it tells the truth.
    val real = if (own.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) carrier else own
    return NetworkState(
        connected = true,
        metered = when {
            real == null -> own.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            real.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> false
            else -> !real.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
        },
        validated = real != null &&
            real.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            real.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
    )
}
