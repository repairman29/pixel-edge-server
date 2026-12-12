package com.d6.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthReportTest {

    private fun diag(gatewayUp: Boolean) =
        JSONObject().put("gateway", JSONObject().put("available", gatewayUp)).put("uptime_ms", 5)

    @Test
    fun `degraded only when no backend can answer`() {
        assertTrue(HealthReport.build(false, "no model", diag(false)).getBoolean("degraded"))
        assertFalse(HealthReport.build(false, null, diag(true)).getBoolean("degraded"))
        assertFalse(HealthReport.build(true, null, diag(false)).getBoolean("degraded"))
        assertTrue(HealthReport.build(false, null, null).getBoolean("degraded"))
    }

    @Test
    fun `keeps legacy fields and merges diagnostics`() {
        val body = HealthReport.build(true, null, diag(true))
        assertTrue(body.getBoolean("ok"))
        assertTrue(body.getBoolean("ready"))
        assertTrue(body.isNull("error"))
        assertEquals(5, body.getInt("uptime_ms"))
        assertTrue(body.getJSONObject("gateway").getBoolean("available"))
    }

    @Test
    fun `diagnostics cannot override core fields`() {
        val body = HealthReport.build(false, "err", JSONObject().put("ok", false).put("ready", true))
        assertTrue(body.getBoolean("ok"))
        assertFalse(body.getBoolean("ready"))
        assertEquals("err", body.getString("error"))
    }

    @Test
    fun `guard block makes local unavailable and degrades without a gateway`() {
        val blocked = HealthReport.build(true, null, diag(false), localBlocked = true)
        assertTrue(blocked.getBoolean("ready"))
        assertFalse(blocked.getBoolean("local_available"))
        assertTrue(blocked.getBoolean("degraded"))

        val withGateway = HealthReport.build(true, null, diag(true), localBlocked = true)
        assertFalse(withGateway.getBoolean("degraded"))
        assertTrue(HealthReport.build(true, null, diag(false)).getBoolean("local_available"))
    }
}
