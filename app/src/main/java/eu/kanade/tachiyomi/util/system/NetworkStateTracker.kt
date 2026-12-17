package eu.kanade.tachiyomi.util.system

import android.content.Context
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

data class NetworkState(
    val isConnected: Boolean,
    val isValidated: Boolean,
    val isWifi: Boolean,
    val networkHandle: Long? = null,
) {
    val isOnline = isConnected && isValidated
}

fun Context.activeNetworkState(): NetworkState {
    val manager = connectivityManager
    val network = manager.activeNetwork
    val capabilities = network?.let(manager::getNetworkCapabilities)
    return capabilities.toNetworkState(network?.networkHandle)
}

private fun NetworkCapabilities?.toNetworkState(networkHandle: Long? = null): NetworkState =
    NetworkState(
        isConnected = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
        isValidated = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        isWifi = this?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
        networkHandle = if (this != null) networkHandle else null,
    )

fun Context.networkStateFlow() = callbackFlow {
    val manager = connectivityManager
    val stateLock = Any()
    var currentNetwork: Network? = null
    var callbackReceived = false
    val networkCallback = object : NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(stateLock) {
                callbackReceived = true
                currentNetwork = network
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            synchronized(stateLock) {
                callbackReceived = true
                if (network == currentNetwork) {
                    trySend(networkCapabilities.toNetworkState(network.networkHandle))
                }
            }
        }

        override fun onLost(network: Network) {
            synchronized(stateLock) {
                callbackReceived = true
                if (currentNetwork == null || network == currentNetwork) {
                    currentNetwork = null
                    trySend(NetworkState(isConnected = false, isValidated = false, isWifi = false))
                }
            }
        }
    }

    manager.registerDefaultNetworkCallback(networkCallback)
    synchronized(stateLock) {
        // A startup snapshot must not replace capabilities already delivered by the callback.
        if (!callbackReceived) {
            currentNetwork = manager.activeNetwork
            val capabilities = currentNetwork?.let(manager::getNetworkCapabilities)
            trySend(capabilities.toNetworkState(currentNetwork?.networkHandle))
        }
    }
    awaitClose {
        manager.unregisterNetworkCallback(networkCallback)
    }
}
