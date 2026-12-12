package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkSnapshotTest {
    private val wifi = NetworkSnapshot(connected = true, validated = true, wifi = true)
    private val wifiVpn = wifi.copy(vpn = true)
    private val cell = NetworkSnapshot(connected = true, validated = true, cellular = true, metered = true)
    private val captive = NetworkSnapshot(connected = true, validated = false, wifi = true)

    @Test
    fun `reconnect when the network comes back`() {
        assertTrue(NetworkSnapshot.shouldReconnect(null, wifi))
        assertTrue(NetworkSnapshot.shouldReconnect(NetworkSnapshot.OFFLINE, wifi))
        assertTrue(NetworkSnapshot.shouldReconnect(captive, wifi))
    }

    @Test
    fun `reconnect when the path changes (wifi to cellular, tailscale up or down)`() {
        assertTrue(NetworkSnapshot.shouldReconnect(wifi, cell))
        assertTrue(NetworkSnapshot.shouldReconnect(wifi, wifiVpn))
        assertTrue(NetworkSnapshot.shouldReconnect(wifiVpn, wifi))
    }

    @Test
    fun `no reconnect while offline, unvalidated, or unchanged`() {
        assertFalse(NetworkSnapshot.shouldReconnect(wifi, NetworkSnapshot.OFFLINE))
        assertFalse(NetworkSnapshot.shouldReconnect(wifi, captive))
        assertFalse(NetworkSnapshot.shouldReconnect(wifi, wifi.copy(metered = true)))
        assertFalse(NetworkSnapshot.shouldReconnect(wifi, wifi))
    }

    @Test
    fun `json shape`() {
        val j = wifiVpn.toJson()
        assertTrue(j.getBoolean("online"))
        assertTrue(j.getBoolean("vpn"))
        assertEquals("wifi", j.getJSONArray("transports").getString(0))
        assertEquals("vpn", j.getJSONArray("transports").getString(1))
        assertFalse(NetworkSnapshot.OFFLINE.toJson().getBoolean("online"))
    }
}
