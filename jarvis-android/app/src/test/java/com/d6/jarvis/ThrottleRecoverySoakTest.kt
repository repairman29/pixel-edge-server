package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Soak: ~1,500 real HTTP requests to HttpApiServer while the battery heats and cools through
 * four cycles (30 → 48 → 30 °C with sensor noise), one request per virtual second. Checks the
 * guard's promises hold at every request, not just at the thresholds a unit test picks.
 */
class ThrottleRecoverySoakTest {

    private val request = Contracts.load("jarvis_api.json").getJSONObject("request").toString()

    @Test
    fun `heat cycles block, throttle and always recover`() {
        val limits = PowerGuard.Limits()
        val noise = Random(20261213)
        JarvisUnderTest().use { jarvis ->
            val cycles = 4
            val half = 180 // 0.1 °C per step
            var lastGenAt: Long? = null
            var blockedSpells = 0
            var wasBlocked = false
            var served = 0
            var refusedHot = 0
            var refusedThrottle = 0
            var ok = 0

            for (step in 0 until cycles * 2 * half) {
                val pos = step % (2 * half)
                val base = 30.0 + 0.1 * (if (pos < half) pos else 2 * half - pos)
                val temp = Math.round((base + (noise.nextDouble() - 0.5) * 0.6) * 10) / 10.0
                jarvis.sensors.setTemp(temp)
                jarvis.sensors.nowMs = step * 1000L

                val before = jarvis.model.generations.get()
                val res = httpPost("${jarvis.url}/v1/chat/completions", request, CLOSE)
                val generated = jarvis.model.generations.get() - before
                val level = jarvis.guard.lastDecision.level
                val at = "step $step, ${temp}°C, $level"

                if (level == PowerGuard.Level.BLOCK && !wasBlocked) blockedSpells++
                wasBlocked = level == PowerGuard.Level.BLOCK

                when (level) {
                    PowerGuard.Level.BLOCK -> {
                        // Never a generation while hot; the gateway is told how long to stay away.
                        assertEquals(at, 503, res.status)
                        assertEquals(at, 0, generated)
                        assertEquals(at, (limits.blockRetryAfterMs / 1000).toString(), res.headers["Retry-After"])
                        assertTrue(at, res.json.getString("error").startsWith("Local inference paused"))
                        assertTrue(at, temp > limits.resumeTempC)
                        refusedHot++
                    }
                    PowerGuard.Level.THROTTLE -> {
                        if (res.status == 200) {
                            assertEquals(at, 1, generated)
                            lastGenAt?.let { assertTrue("$at: started ${step * 1000L - it}ms after the last", step * 1000L - it >= limits.throttleCooldownMs) }
                            lastGenAt = step * 1000L
                            served++
                        } else {
                            assertEquals(at, 503, res.status)
                            assertEquals(at, 0, generated)
                            val wait = res.headers["Retry-After"]!!.toLong()
                            assertTrue(at, wait in 1..limits.throttleCooldownMs / 1000)
                            // The promised slot is real: lastGen + cooldown.
                            assertEquals(at, PowerGuard.retryAfterSeconds(lastGenAt!! + limits.throttleCooldownMs - step * 1000L), wait)
                            refusedThrottle++
                        }
                    }
                    PowerGuard.Level.OK -> {
                        // Cool again: every request is served, with no cooldown.
                        assertEquals(at, 200, res.status)
                        assertEquals(at, 1, generated)
                        assertTrue(at, temp < limits.throttleTempC)
                        lastGenAt = step * 1000L
                        ok++
                    }
                }
            }

            // Noise (±0.3 °C) is far inside the 3 °C hysteresis band: one block spell per cycle.
            assertEquals(cycles, blockedSpells)
            assertFalse(wasBlocked) // ended cool
            assertTrue(refusedHot > 0 && refusedThrottle > 0 && served > 0 && ok > 0)
            assertEquals(served + ok, jarvis.model.generations.get())
        }
    }

    @Test
    fun `low battery blocks until the phone is plugged in`() {
        JarvisUnderTest().use { jarvis ->
            fun post() = httpPost("${jarvis.url}/v1/chat/completions", request, CLOSE)
            var pct = 30
            var now = 0L
            while (pct > 10) {
                jarvis.sensors.snapshot = jarvis.sensors.snapshot.copy(batteryPct = pct, charging = false)
                jarvis.sensors.nowMs = now
                val res = post()
                if (pct <= 15) {
                    assertEquals("$pct%", 503, res.status)
                    assertTrue(res.json.getString("error").contains("battery $pct% and not charging"))
                } else {
                    assertEquals("$pct%", 200, res.status)
                }
                pct--
                now += 60_000
            }
            // A reading that creeps back up without charging stays latched until 20%.
            jarvis.sensors.snapshot = jarvis.sensors.snapshot.copy(batteryPct = 18)
            assertEquals(503, post().status)
            // Plugged in at 11%: recovers on the very next request.
            jarvis.sensors.snapshot = jarvis.sensors.snapshot.copy(batteryPct = 11, charging = true)
            assertEquals(200, post().status)
            // Unplugged at 18%: charging cleared the latch, so it stays available.
            jarvis.sensors.snapshot = jarvis.sensors.snapshot.copy(batteryPct = 18, charging = false)
            assertEquals(200, post().status)
        }
    }
}

/**
 * NanoHTTPD writes headers and body in separate small packets; on a kept-alive connection that
 * meets the client's delayed ACK (~40 ms per request). A fresh connection per request keeps the
 * soak fast and still goes through the full HTTP stack.
 */
private val CLOSE = mapOf("Connection" to "close")
