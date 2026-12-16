package com.subtracks.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

enum class NetworkMode(
    val key: String,
) {
    Wifi("wifi"),
    Mobile("mobile"),
}

internal fun networkModeFor(
    metered: Boolean?,
    last: NetworkMode,
): NetworkMode =
    when (metered) {
        true -> NetworkMode.Mobile
        false -> NetworkMode.Wifi
        null -> last
    }

fun networkMode(context: Context): Flow<NetworkMode> {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    return callbackFlow {
        var last = NetworkMode.Wifi

        fun push(capabilities: NetworkCapabilities?) {
            val metered = capabilities?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            last = networkModeFor(metered, last)
            this@callbackFlow.trySend(last)
        }
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = push(connectivity?.getNetworkCapabilities(network))

                override fun onLost(network: Network) = push(null)

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) = push(capabilities)
            }
        push(connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) })
        val registered = runCatching { connectivity?.registerDefaultNetworkCallback(callback) }.isSuccess
        awaitClose { if (registered) runCatching { connectivity?.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()
}

fun downloadsAllowed(
    context: Context,
    allowMetered: Flow<Boolean>,
): Flow<Boolean> = downloadsAllowed(networkMode(context), networkAvailable(context), allowMetered)

internal fun downloadsAllowed(
    mode: Flow<NetworkMode>,
    available: Flow<Boolean>,
    allowMetered: Flow<Boolean>,
): Flow<Boolean> =
    combine(mode, available, allowMetered) { current, online, allowed ->
        online && (current != NetworkMode.Mobile || allowed)
    }.distinctUntilChanged()

fun networkAvailable(context: Context): Flow<Boolean> {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    // Conflated, not distinct: switching between two available networks must still re-notify so the
    // replay retries against the (possibly different) newly active route to the server.
    // Android's NetworkCallback docs warn that ConnectivityManager queries made from inside a callback
    // can return stale state: in onLost, activeNetwork may still be the network that was just lost.
    // So each callback reports what its own arguments say, and activeNetwork is read only up front.
    return callbackFlow {
        fun hasInternet(capabilities: NetworkCapabilities?) =
            // INTERNET, not VALIDATED: a LAN-only server is reachable without internet validation.
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trySend(hasInternet(connectivity?.getNetworkCapabilities(network)))
                }

                override fun onLost(network: Network) {
                    trySend(false)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    trySend(hasInternet(capabilities))
                }
            }
        trySend(hasInternet(connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }))
        val registered = runCatching { connectivity?.registerDefaultNetworkCallback(callback) }.isSuccess
        awaitClose { if (registered) runCatching { connectivity?.unregisterNetworkCallback(callback) } }
    }.conflate()
}
