package com.d6.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

/**
 * contracts/thermal_traces.json: PowerGuard must give the same level at every step as server.py's
 * EdgeGuard, on the hand-written traces and on a 20,000-step deterministic random walk.
 */
class PowerGuardContractTest {

    private val doc = Contracts.load("thermal_traces.json")

    private fun snapshot(step: JSONObject) = DeviceSnapshot(
        batteryPct = if (step.isNull("pct")) null else step.getInt("pct"),
        charging = if (step.isNull("charging")) null else step.getBoolean("charging"),
        batteryTempC = if (step.isNull("temp_c")) null else step.getDouble("temp_c")
    )

    @Test
    fun `fixture limits are PowerGuard's defaults`() {
        val l = doc.getJSONObject("limits")
        val d = PowerGuard.Limits()
        assertEquals(d.throttleTempC, l.getDouble("throttle_temp_c"), 0.0)
        assertEquals(d.blockTempC, l.getDouble("block_temp_c"), 0.0)
        assertEquals(d.resumeTempC, l.getDouble("resume_temp_c"), 0.0)
        assertEquals(d.lowBatteryPct, l.getInt("low_battery_pct"))
        assertEquals(d.resumeBatteryPct, l.getInt("resume_battery_pct"))
    }

    @Test
    fun `hand traces`() {
        val traces = doc.getJSONArray("traces")
        for (i in 0 until traces.length()) {
            val trace = traces.getJSONObject(i)
            val guard = PowerGuard()
            val steps = trace.getJSONArray("steps")
            for (j in 0 until steps.length()) {
                val step = steps.getJSONObject(j)
                val d = guard.evaluate(snapshot(step))
                val where = "${trace.getString("name")} step $j ($step)"
                assertEquals(where, step.getString("expect"), d.level.name.lowercase())
                if (step.has("reasons")) assertEquals(where, step.getInt("reasons"), d.reasons.size)
            }
        }
    }

    /** The walk described in the fixture's soak.description. */
    private fun walk(seed: Long, steps: Int): List<DeviceSnapshot> {
        var x = seed
        fun next(): Long {
            x = x * 6364136223846793005L + 1442695040888963407L // wraps mod 2^64
            return x ushr 33
        }
        var tenths = 350L
        var pct = 60
        var charging = false
        return List(steps) {
            tenths = (tenths + next() % 21 - 10).coerceIn(250, 520)
            if (next() % 100 < 2) charging = !charging
            if (next() % 7 == 0L) pct = if (charging) minOf(100, pct + 1) else maxOf(0, pct - 1)
            if (next() % 500 == 0L) DeviceSnapshot()
            else DeviceSnapshot(batteryPct = pct, charging = charging, batteryTempC = tenths / 10.0)
        }
    }

    @Test
    fun `soak walk gives the same level sequence as EdgeGuard`() {
        val soak = doc.getJSONObject("soak")
        val guard = PowerGuard()
        val letters = walk(soak.getLong("seed"), soak.getInt("steps"))
            .map { guard.evaluate(it).level.name.first() }
            .joinToString("")
        val expected = soak.getJSONObject("expected")
        val counts = expected.getJSONObject("counts")
        for (k in counts.keys()) assertEquals(k, counts.getInt(k), letters.count { it == k.first() })
        assertEquals(expected.getInt("transitions"), letters.zipWithNext().count { (a, b) -> a != b })
        val sha = MessageDigest.getInstance("SHA-256").digest(letters.toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected.getString("levels_sha256"), sha)
    }
}
