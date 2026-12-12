package com.d6.jarvis

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log

/**
 * Follows the default network (Wi-Fi, cellular, VPN such as Tailscale) and reports changes.
 * [onChange] gets the previous and current [NetworkSnapshot]; the decision logic lives in
 * [NetworkSnapshot.shouldReconnect] so it can be unit-tested. Needs ACCESS_NETWORK_STATE.
 */
class NetworkWatcher(
    context: Context,
    private val onChange: (previous: NetworkSnapshot?, current: NetworkSnapshot) -> Unit
) {
    companion object {
        private const val TAG = "NetworkWatcher"

        fun snapshotOf(caps: NetworkCapabilities?): NetworkSnapshot {
            if (caps == null) return NetworkSnapshot.OFFLINE
            return NetworkSnapshot(
                connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            )
        }
    }

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    var current: NetworkSnapshot = snapshotOf(cm.getNetworkCapabilities(cm.activeNetwork))
        private set

    @Volatile
    var changeCount = 0
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            update(snapshotOf(caps))
        }

        override fun onLost(network: Network) {
            update(NetworkSnapshot.OFFLINE)
        }
    }

    private var registered = false

    @Synchronized
    private fun update(next: NetworkSnapshot) {
        val prev = current
        if (prev == next) return
        current = next
        changeCount++
        Log.i(TAG, "network ${if (next.online) "online" else "offline"} transports=${next.transports()}")
        try {
            onChange(prev, next)
        } catch (e: Exception) {
            Log.e(TAG, "onChange failed", e)
        }
    }

    fun start() {
        if (registered) return
        try {
            cm.registerDefaultNetworkCallback(callback)
            registered = true
        } catch (e: Exception) {
            // SecurityException without ACCESS_NETWORK_STATE, or too many callbacks.
            Log.e(TAG, "registerDefaultNetworkCallback failed", e)
        }
    }

    fun stop() {
        if (!registered) return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterNetworkCallback failed: ${e.message}")
        }
        registered = false
    }

    fun diagnostics() = current.toJson().apply { put("changes", changeCount) }
}
