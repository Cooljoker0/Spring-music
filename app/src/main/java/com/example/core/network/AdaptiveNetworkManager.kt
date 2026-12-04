package com.example.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

enum class NetworkTier {
    OFFLINE,
    SLOW,
    NORMAL,
    FAST
}

data class NetworkStatus(
    val tier: NetworkTier = NetworkTier.NORMAL,
    val isConnected: Boolean = true,
    val isMetered: Boolean = false,
    val downstreamKbps: Int = 5_000,
    val upstreamKbps: Int = 1_500,
    val label: String = "Connected"
) {
    val connectTimeoutMs: Int
        get() = when (tier) {
            NetworkTier.OFFLINE -> 4_000
            NetworkTier.SLOW -> 24_000
            NetworkTier.NORMAL -> 15_000
            NetworkTier.FAST -> 10_000
        }

    val readTimeoutMs: Int
        get() = when (tier) {
            NetworkTier.OFFLINE -> 5_000
            NetworkTier.SLOW -> 35_000
            NetworkTier.NORMAL -> 20_000
            NetworkTier.FAST -> 15_000
        }

    val maxConcurrentSearchQueries: Int
        get() = when (tier) {
            NetworkTier.OFFLINE -> 0
            NetworkTier.SLOW -> 2
            NetworkTier.NORMAL -> 4
            NetworkTier.FAST -> 8
        }
}

object AdaptiveNetworkManager {
    private val initialized = AtomicBoolean(false)
    private var connectivityManager: ConnectivityManager? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var testOverride: NetworkStatus? = null

    private val _networkStatus = MutableStateFlow(NetworkStatus())
    val networkStatus: StateFlow<NetworkStatus> = _networkStatus.asStateFlow()

    private val _connectivityRestoredEvents = MutableSharedFlow<NetworkStatus>(extraBufferCapacity = 4)
    val connectivityRestoredEvents: SharedFlow<NetworkStatus> = _connectivityRestoredEvents.asSharedFlow()

    val currentStatus: NetworkStatus
        get() = testOverride ?: _networkStatus.value

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) {
            refreshCurrentNetwork()
            return
        }
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        connectivityManager = cm
        refreshCurrentNetwork()

        if (cm != null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refreshCurrentNetwork()
                }

                override fun onLost(network: Network) {
                    refreshCurrentNetwork()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    updateFromCapabilities(networkCapabilities)
                }
            }
            registeredCallback = callback
            runCatching { cm.registerDefaultNetworkCallback(callback) }
        }
    }

    fun refreshCurrentNetwork() {
        testOverride?.let {
            emitStatus(it)
            return
        }
        val cm = connectivityManager ?: return
        val active = runCatching { cm.activeNetwork }.getOrNull()
        val caps = if (active != null) runCatching { cm.getNetworkCapabilities(active) }.getOrNull() else null
        updateFromCapabilities(caps)
    }

    private fun updateFromCapabilities(caps: NetworkCapabilities?) {
        testOverride?.let {
            emitStatus(it)
            return
        }
        val next = classifyCapabilities(caps)
        emitStatus(next)
    }

    private fun emitStatus(next: NetworkStatus) {
        val previous = _networkStatus.value
        _networkStatus.value = next
        if (!previous.isConnected && next.isConnected) {
            _connectivityRestoredEvents.tryEmit(next)
        }
    }

    fun classifyCapabilities(caps: NetworkCapabilities?): NetworkStatus {
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return NetworkStatus(
                tier = NetworkTier.OFFLINE,
                isConnected = false,
                isMetered = false,
                downstreamKbps = 0,
                upstreamKbps = 0,
                label = "Offline"
            )
        }

        val isWifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val downKbps = caps.linkDownstreamBandwidthKbps.coerceAtLeast(0)
        val upKbps = caps.linkUpstreamBandwidthKbps.coerceAtLeast(0)

        return classifyBandwidth(
            isConnected = true,
            isWifiOrEthernet = isWifiOrEthernet,
            isMetered = isMetered,
            downstreamKbps = downKbps,
            upstreamKbps = upKbps
        )
    }

    fun classifyBandwidth(
        isConnected: Boolean,
        isWifiOrEthernet: Boolean,
        isMetered: Boolean,
        downstreamKbps: Int,
        upstreamKbps: Int = downstreamKbps / 3
    ): NetworkStatus {
        if (!isConnected) {
            return NetworkStatus(
                tier = NetworkTier.OFFLINE,
                isConnected = false,
                isMetered = isMetered,
                downstreamKbps = 0,
                upstreamKbps = 0,
                label = "Offline"
            )
        }

        val tier = when {
            downstreamKbps in 1..450 -> NetworkTier.SLOW
            isWifiOrEthernet && (downstreamKbps == 0 || downstreamKbps >= 4_000) -> NetworkTier.FAST
            downstreamKbps >= 5_000 -> NetworkTier.FAST
            else -> NetworkTier.NORMAL
        }

        val label = when (tier) {
            NetworkTier.OFFLINE -> "Offline"
            NetworkTier.SLOW -> if (downstreamKbps in 1..150) "2G / Edge" else "Weak 3G"
            NetworkTier.NORMAL -> if (isMetered) "3G / 4G" else "Standard Wi-Fi"
            NetworkTier.FAST -> if (isWifiOrEthernet) "Fast Wi-Fi" else "Fast 4G/5G"
        }

        return NetworkStatus(
            tier = tier,
            isConnected = true,
            isMetered = isMetered,
            downstreamKbps = downstreamKbps,
            upstreamKbps = upstreamKbps,
            label = label
        )
    }

    @VisibleForTesting
    fun setTestOverride(status: NetworkStatus?) {
        testOverride = status
        if (status != null) {
            emitStatus(status)
        } else {
            refreshCurrentNetwork()
        }
    }
}
