package xyz.wraithnet.phantom.ui.home

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import xyz.wraithnet.phantom.service.physicalNetwork

// Callbacks only signal change. Android may already have switched again by
// the time we read the current underlying route.
internal fun ConnectivityManager.pingNetworks() = callbackFlow {
    fun changed() { trySend(Unit) }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = changed()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = changed()
    }
    val registered = runCatching { registerDefaultNetworkCallback(callback) }.isSuccess
    changed()
    awaitClose { if (registered) runCatching { unregisterNetworkCallback(callback) } }
}.conflate().map { runCatching { physicalNetwork() }.getOrNull() }.distinctUntilChanged()
