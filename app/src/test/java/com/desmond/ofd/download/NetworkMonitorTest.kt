package com.desmond.ofd.download

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkMonitorTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = shadowOf(context.getSystemService(ConnectivityManager::class.java))
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val states = mutableListOf<NetworkState>()
    private val network: Network = ShadowNetwork.newInstance(1)

    @After fun tearDown() = scope.cancel()

    @Test fun reports_a_missing_network_although_android_calls_nothing_then() {
        manager.setActiveNetworkInfo(null)
        watch()
        assertEquals(listOf(NetworkState(connected = false)), states)
    }

    @Test fun wifi_is_unmetered_and_mobile_data_is_metered() {
        watch()
        announce(capabilities(WIFI, NOT_METERED, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = false, validated = true), states.last())
        announce(capabilities(CELLULAR, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = true, validated = true), states.last())
        announce(capabilities(CELLULAR, VALIDATED, NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))
        assertEquals(NetworkState(connected = true, metered = false, validated = true), states.last())
        callback().onLost(network)
        assertEquals(NetworkState(connected = false), states.last())
    }

    @Test fun a_vpn_is_as_good_as_the_network_that_carries_it() {
        watch()
        // Android calls the VPN metered and validated, whatever is below it.
        fun vpnOver(carrier: NetworkCapabilities) {
            carrierCallback().onCapabilitiesChanged(network, carrier)
            announce(capabilities(VPN, VALIDATED).also { shadowOf(it).addTransportType(WIFI) })
        }
        vpnOver(capabilities(WIFI, NOT_METERED, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = false, validated = true), states.last())
        // The router loses its line, and Android notices.
        carrierCallback().onCapabilitiesChanged(network, capabilities(WIFI, NOT_METERED))
        assertEquals(NetworkState(connected = true, metered = false, validated = false), states.last())
        // The phone joins a hotspot, and then leaves for mobile data.
        carrierCallback().onCapabilitiesChanged(network, capabilities(WIFI, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = true, validated = true), states.last())
        carrierCallback().onCapabilitiesChanged(network, capabilities(CELLULAR, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = true, validated = true), states.last())
        // Nothing is left below it.
        carrierCallback().onLost(network)
        assertEquals(NetworkState(connected = true, metered = false, validated = false), states.last())
    }

    @Test fun what_the_app_uses_decides_when_there_is_no_vpn() {
        watch()
        carrierCallback().onCapabilitiesChanged(network, capabilities(CELLULAR, VALIDATED))
        announce(capabilities(WIFI, NOT_METERED, VALIDATED))
        assertEquals(NetworkState(connected = true, metered = false, validated = true), states.last())
    }

    @Test fun an_interrupted_network_is_in_doubt_but_tried_all_the_same() {
        watch()
        announce(capabilities(CELLULAR, VALIDATED).also { shadowOf(it).removeCapability(NOT_SUSPENDED) })
        assertEquals(false, states.last().validated)
        assertTrue(states.last().connected)
    }

    @Test fun says_nothing_about_an_active_network_until_android_has_described_it() {
        // The app may be blocked, or the network a VPN with nothing below it.
        watch()
        assertTrue(states.isEmpty())
        callback().onAvailable(network)
        callback().onCapabilitiesChanged(network, capabilities(WIFI, NOT_METERED, VALIDATED))
        assertTrue(states.isEmpty())
        callback().onBlockedStatusChanged(network, true)
        assertEquals(listOf(NetworkState(connected = false)), states)
    }

    @Test fun a_blocked_network_never_counts_as_connected() {
        manager.setActiveNetworkInfo(null)
        watch()
        announce(capabilities(WIFI, NOT_METERED, VALIDATED), blocked = true)
        assertEquals("no short appearance as connected", listOf(NetworkState(connected = false)), states)
        callback().onBlockedStatusChanged(network, false)
        assertEquals(NetworkState(connected = true, metered = false, validated = true), states.last())
    }

    @Test fun a_network_without_internet_access_is_none_and_an_unchecked_one_is_marked() {
        watch()
        announce(capabilities(WIFI, NOT_METERED).also { shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) })
        assertEquals(NetworkState(connected = false), states.last())
        announce(capabilities(WIFI, NOT_METERED))
        assertEquals(NetworkState(connected = true, metered = false, validated = false), states.last())
    }

    @Test fun repeats_nothing_and_stops_listening_with_its_collector() {
        watch()
        repeat(3) { announce(capabilities(WIFI, NOT_METERED, VALIDATED)) }
        assertEquals(1, states.count { it == NetworkState(connected = true, metered = false, validated = true) })
        scope.cancel()
        assertTrue(manager.networkCallbacks.isEmpty())
    }

    private fun watch() {
        scope.launch { networkStates(context).collect(states::add) }
    }

    /** The callback about the network the app uses, and the one about the network below a VPN. */
    private fun callback() = callbacks().second
    private fun carrierCallback() = callbacks().first
    private fun callbacks(): Pair<ConnectivityManager.NetworkCallback, ConnectivityManager.NetworkCallback> {
        // Only the one about the own network wants to know whether the app is blocked.
        val (own, carrier) = manager.networkCallbacks.partition { callback ->
            callback.javaClass.declaredMethods.any { it.name == "onBlockedStatusChanged" }
        }
        return carrier.single() to own.single()
    }

    /** The calls Android makes, in its order, when a network becomes the default one. */
    private fun announce(capabilities: NetworkCapabilities, blocked: Boolean = false) {
        callback().onAvailable(network)
        callback().onCapabilitiesChanged(network, capabilities)
        callback().onBlockedStatusChanged(network, blocked)
    }

    private fun capabilities(transport: Int, vararg present: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).clearCapabilities()
            shadowOf(it).addTransportType(transport)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(it).addCapability(NOT_SUSPENDED)
            present.forEach(shadowOf(it)::addCapability)
        }

    private companion object {
        const val WIFI = NetworkCapabilities.TRANSPORT_WIFI
        const val CELLULAR = NetworkCapabilities.TRANSPORT_CELLULAR
        const val VPN = NetworkCapabilities.TRANSPORT_VPN
        const val NOT_METERED = NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        const val VALIDATED = NetworkCapabilities.NET_CAPABILITY_VALIDATED
        const val NOT_SUSPENDED = NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED
    }
}
