package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerGuardTest {

    private fun snap(temp: Double? = 30.0, thermal: Int? = ThermalStatus.NONE, pct: Int? = 80, charging: Boolean? = false) =
        DeviceSnapshot(batteryPct = pct, charging = charging, batteryTempC = temp, thermalStatus = thermal)

    @Test
    fun `cool and charged is ok`() {
        val d = PowerGuard().evaluate(snap())
        assertEquals(PowerGuard.Level.OK, d.level)
        assertTrue(d.reasons.isEmpty())
    }

    @Test
    fun `unknown readings fail open`() {
        val d = PowerGuard().evaluate(DeviceSnapshot())
        assertEquals(PowerGuard.Level.OK, d.level)
    }

    @Test
    fun `warm battery throttles and hot battery blocks`() {
        val g = PowerGuard()
        assertEquals(PowerGuard.Level.THROTTLE, g.evaluate(snap(temp = 40.5)).level)
        val hot = g.evaluate(snap(temp = 45.0))
        assertEquals(PowerGuard.Level.BLOCK, hot.level)
        assertFalse(hot.allowsLocalInference)
        assertTrue(hot.reasons.single().contains("45.0"))
    }

    @Test
    fun `temperature block holds until the resume threshold`() {
        val g = PowerGuard()
        assertEquals(PowerGuard.Level.BLOCK, g.evaluate(snap(temp = 46.0)).level)
        // Cooled below the block threshold but still above resume: stay blocked (no flapping).
        assertEquals(PowerGuard.Level.BLOCK, g.evaluate(snap(temp = 43.0)).level)
        // At resume: released, but still warm enough to throttle.
        assertEquals(PowerGuard.Level.THROTTLE, g.evaluate(snap(temp = 42.0)).level)
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(temp = 35.0)).level)
        // Without the latch, 43 °C only throttles.
        assertEquals(PowerGuard.Level.THROTTLE, PowerGuard().evaluate(snap(temp = 43.0)).level)
    }

    @Test
    fun `android thermal status throttles at moderate and blocks at severe`() {
        val g = PowerGuard()
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(thermal = ThermalStatus.LIGHT)).level)
        assertEquals(PowerGuard.Level.THROTTLE, g.evaluate(snap(thermal = ThermalStatus.MODERATE)).level)
        val d = g.evaluate(snap(thermal = ThermalStatus.CRITICAL))
        assertEquals(PowerGuard.Level.BLOCK, d.level)
        assertTrue(d.reasons.single().contains("critical"))
    }

    @Test
    fun `low battery blocks unless charging, with hysteresis`() {
        val g = PowerGuard()
        assertEquals(PowerGuard.Level.BLOCK, g.evaluate(snap(pct = 15)).level)
        assertEquals(PowerGuard.Level.BLOCK, g.evaluate(snap(pct = 18)).level)
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(pct = 20)).level)
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(pct = 18)).level)
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(pct = 5, charging = true)).level)
        // Unknown charging state never blocks.
        assertEquals(PowerGuard.Level.OK, g.evaluate(snap(pct = 5, charging = null)).level)
    }

    @Test
    fun `block reasons accumulate`() {
        val d = PowerGuard().evaluate(snap(temp = 47.0, thermal = ThermalStatus.SEVERE, pct = 10))
        assertEquals(3, d.reasons.size)
    }

    @Test
    fun `admit refuses while blocked with a retry hint`() {
        val g = PowerGuard()
        val a = g.admit(snap(temp = 50.0), nowMs = 0)
        assertFalse(a.allowed)
        assertEquals(g.limits.blockRetryAfterMs, a.retryAfterMs)
        assertTrue(a.reason!!.startsWith("Local inference paused"))
    }

    @Test
    fun `admit spaces generations while throttled`() {
        val g = PowerGuard(PowerGuard.Limits(throttleCooldownMs = 20_000))
        val warm = snap(temp = 41.0)
        assertTrue(g.admit(warm, nowMs = 1_000).allowed)
        val denied = g.admit(warm, nowMs = 6_000)
        assertFalse(denied.allowed)
        assertEquals(15_000, denied.retryAfterMs)
        assertTrue(denied.reason!!.contains("next slot in 15s"))
        assertTrue(g.admit(warm, nowMs = 21_000).allowed)
        // OK level never waits, even right after a start.
        assertTrue(g.admit(snap(), nowMs = 21_001).allowed)
    }

    @Test
    fun `retry after header rounds up to whole seconds`() {
        assertEquals(1, PowerGuard.retryAfterSeconds(0))
        assertEquals(1, PowerGuard.retryAfterSeconds(1))
        assertEquals(15, PowerGuard.retryAfterSeconds(14_001))
        assertEquals(60, PowerGuard.retryAfterSeconds(60_000))
    }

    @Test
    fun `json exposes level, reasons and limits`() {
        val g = PowerGuard()
        val j = g.toJson(g.evaluate(snap(temp = 46.0)))
        assertEquals("block", j.getString("level"))
        assertFalse(j.getBoolean("local_inference_allowed"))
        assertEquals(1, j.getJSONArray("reasons").length())
        assertEquals(45.0, j.getJSONObject("limits").getDouble("block_temp_c"), 0.0)

        val dev = snap(temp = 36.6, thermal = ThermalStatus.MODERATE).toJson()
        assertEquals("moderate", dev.getString("thermal"))
        assertEquals(36.6, dev.getDouble("battery_temp_c"), 0.0)
        assertTrue(DeviceSnapshot().toJson().isNull("battery_pct"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `limits reject resume above block`() {
        PowerGuard.Limits(blockTempC = 45.0, resumeTempC = 46.0)
    }

    @Test
    fun `refund gives back a throttle slot only if nothing was admitted since`() {
        val g = PowerGuard()
        val hot = snap(temp = 41.0)
        val first = g.admit(hot, 0)
        assertTrue(first.allowed)
        val second = g.admit(hot, 1_000)
        assertFalse(second.allowed) // cooldown from the first
        g.refund(second) // refusals carry nothing to refund
        assertFalse(g.admit(hot, 1_000).allowed)

        g.refund(first) // the first never ran
        val third = g.admit(hot, 2_000)
        assertTrue(third.allowed)
        val fourth = g.admit(snap(temp = 30.0), 3_000) // OK level also records a start
        g.refund(third) // stale: a later admission was recorded, so nothing changes
        assertFalse(g.admit(hot, 4_000).allowed) // cooldown runs from 3_000
        g.refund(fourth)
        assertFalse(g.admit(hot, 4_001).allowed) // back to the cooldown from 2_000
        assertTrue(g.admit(hot, 22_000).allowed)
    }
}
