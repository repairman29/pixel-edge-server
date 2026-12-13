package com.d6.jarvis

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Producer side of contracts/jarvis_api.json: the real HttpApiServer, driven into each state the
 * gateways must handle, answers with exactly the status, Retry-After and body the fixture pins.
 * The Python and Rust gateways replay the same fixture as consumers.
 */
class JarvisApiContractTest {

    private val api = Contracts.load("jarvis_api.json")
    private val request = api.getJSONObject("request").toString()
    private val endpoint = api.getString("endpoint")

    /** Puts a fresh server into the case's state and returns it. */
    private fun serverFor(case: JSONObject): JarvisUnderTest {
        val state = case.getJSONObject("state")
        val jarvis = JarvisUnderTest()
        when (state.getString("model")) {
            "not_loaded" -> jarvis.model.ready = false
            "busy" -> jarvis.model.failure = ModelBusyException(state.getLong("retry_after_ms"))
            "timeout" -> jarvis.model.failure = ModelTimeoutException(state.getLong("timeout_ms"))
            "ready" -> state.optString("reply").takeIf { it.isNotEmpty() }?.let { r -> jarvis.model.reply = { r } }
        }
        if (state.has("battery_temp_c")) jarvis.sensors.setTemp(state.getDouble("battery_temp_c"))
        if (state.optString("guard") == "throttle_cooldown") {
            // One generation just started; the next request comes `wait_ms` before the slot reopens.
            assertTrue(jarvis.guard.admit(jarvis.sensors.snapshot, 0).allowed)
            jarvis.sensors.nowMs = jarvis.guard.limits.throttleCooldownMs - state.getLong("wait_ms")
        }
        return jarvis
    }

    @Test
    fun `every case matches the fixture`() {
        val cases = api.getJSONArray("cases")
        assertEquals(6, cases.length())
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val name = case.getString("name")
            serverFor(case).use { jarvis ->
                val res = httpPost(jarvis.url + endpoint, request)
                assertEquals(name, case.getInt("status"), res.status)
                val retryAfter = if (case.isNull("retry_after_s")) null else case.getInt("retry_after_s").toString()
                assertEquals("$name Retry-After", retryAfter, res.headers["Retry-After"])

                val expected = case.getJSONObject("body")
                val actual = res.json
                if (res.status == 200) {
                    // id and created are generated per response; everything else is fixed.
                    for (k in listOf("id", "created")) {
                        assertTrue("$name $k", actual.has(k))
                        expected.remove(k)
                        actual.remove(k)
                    }
                    assertEquals(1, jarvis.model.generations.get())
                } else {
                    assertTrue("$name error text", actual.getString("error").contains(case.getString("error_contains")))
                    assertEquals("$name generations", 0, jarvis.model.generations.get())
                }
                assertTrue("$name body\nexpected $expected\nactual   $actual", expected.similar(actual))
            }
        }
    }

    @Test
    fun `the guard is asked once per request and only when the model is ready`() {
        JarvisUnderTest().use { jarvis ->
            httpPost(jarvis.url + endpoint, request)
            assertEquals(1, jarvis.admissions.get())
            jarvis.model.ready = false
            httpPost(jarvis.url + endpoint, request)
            assertEquals(1, jarvis.admissions.get())
        }
    }

    @Test
    fun `producer-only refusals match the fixture`() {
        val cases = api.getJSONArray("producer_only")
        JarvisUnderTest().use { jarvis ->
            for (i in 0 until cases.length()) {
                val case = cases.getJSONObject(i)
                val headers = case.getJSONObject("headers")
                val contentType = headers.optString("Content-Type", "application/json")
                val extra = headers.keys().asSequence().filter { it != "Content-Type" }.associateWith { headers.getString(it) }
                val res = httpPost(jarvis.url + endpoint, request, extra, contentType)
                assertEquals(case.getString("name"), case.getInt("status"), res.status)
                assertTrue(case.getString("name"), res.json.getString("error").contains(case.getString("error_contains")))
                assertNull(res.headers["Retry-After"])
            }
            assertEquals(0, jarvis.model.generations.get())
        }
    }
}
