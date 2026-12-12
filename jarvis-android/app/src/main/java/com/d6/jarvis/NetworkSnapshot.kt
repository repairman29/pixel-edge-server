package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject

/**
 * What the default network looks like right now. Built from Android's NetworkCapabilities by
 * NetworkWatcher; pure so the "should we reconnect?" rule is unit-tested.
 *
 * Tailscale (and any other VPN app) shows up as the VPN transport on the default network; Android
 * doesn't tell an app which VPN it is, so `vpn` means "a VPN is up", not "Tailscale is up".
 */
data class NetworkSnapshot(
    val connected: Boolean,
    val validated: Boolean = false,
    val wifi: Boolean = false,
    val cellular: Boolean = false,
    val ethernet: Boolean = false,
    val vpn: Boolean = false,
    val metered: Boolean = false
) {
    /** Connected and Android has verified it reaches the internet. */
    val online: Boolean get() = connected && validated

    fun transports(): List<String> = buildList {
        if (wifi) add("wifi")
        if (cellular) add("cellular")
        if (ethernet) add("ethernet")
        if (vpn) add("vpn")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("connected", connected)
        put("validated", validated)
        put("online", online)
        put("transports", JSONArray(transports()))
        put("vpn", vpn)
        put("metered", metered)
    }

    companion object {
        val OFFLINE = NetworkSnapshot(connected = false)

        /**
         * Should long-lived connections (the Telegram long poll) be torn down and retried now?
         * True when the network just became usable, or when it stayed usable but the path changed
         * (Wi-Fi <-> cellular, VPN up/down): sockets opened on the old path are usually dead and
         * would otherwise sit until their read timeout.
         */
        fun shouldReconnect(previous: NetworkSnapshot?, current: NetworkSnapshot): Boolean {
            if (!current.online) return false
            if (previous == null || !previous.online) return true
            return previous.transports() != current.transports()
        }
    }
}
