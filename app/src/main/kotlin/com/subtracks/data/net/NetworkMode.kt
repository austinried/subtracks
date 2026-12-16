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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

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

internal data class NetworkState(
    val mode: NetworkMode,
    val online: Boolean,
)

/**
 * The default network as one stream, so the mode and availability that gate downloads always change
 * together. Android's NetworkCallback docs warn that ConnectivityManager queries made from inside a
 * callback can return stale state (in onLost, activeNetwork may still be the lost network), so each
 * callback reports what its own arguments say and activeNetwork is read only up front. A network the
 * app is blocked from (API 29+ onBlockedStatusChanged) counts as no network.
 */
private fun networkStates(context: Context): Flow<NetworkState> {
    val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    val capabilities =
        callbackFlow {
            var current: NetworkCapabilities? = null
            var blocked = false

            fun push() = trySend(current.takeUnless { blocked })

            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        current = connectivity?.getNetworkCapabilities(network)
                        push()
                    }

                    override fun onLost(network: Network) {
                        current = null
                        blocked = false
                        push()
                    }

                    override fun onCapabilitiesChanged(
                        network: Network,
                        capabilities: NetworkCapabilities,
                    ) {
                        current = capabilities
                        push()
                    }

                    override fun onBlockedStatusChanged(
                        network: Network,
                        isBlocked: Boolean,
                    ) {
                        blocked = isBlocked
                        push()
                    }
                }
            current = connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
            push()
            val registered = runCatching { connectivity?.registerDefaultNetworkCallback(callback) }.isSuccess
            awaitClose { if (registered) runCatching { connectivity?.unregisterNetworkCallback(callback) } }
        }
    return flow {
        var mode = NetworkMode.Wifi
        capabilities.collect { current ->
            mode = networkModeFor(current?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }, mode)
            // INTERNET, not VALIDATED: a LAN-only server is reachable without internet validation.
            emit(NetworkState(mode, current?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true))
        }
    }
}

fun networkMode(context: Context): Flow<NetworkMode> = networkStates(context).map { it.mode }.distinctUntilChanged()

// Conflated, not distinct: switching between two available networks must still re-notify so the
// replay retries against the (possibly different) newly active route to the server.
fun networkAvailable(context: Context): Flow<Boolean> = networkStates(context).map { it.online }.conflate()

fun downloadsAllowed(
    context: Context,
    allowMetered: Flow<Boolean>,
): Flow<Boolean> = downloadsAllowed(networkStates(context), allowMetered)

internal fun downloadsAllowed(
    network: Flow<NetworkState>,
    allowMetered: Flow<Boolean>,
): Flow<Boolean> =
    combine(network, allowMetered) { state, allowed ->
        state.online && (state.mode != NetworkMode.Mobile || allowed)
    }.distinctUntilChanged()
