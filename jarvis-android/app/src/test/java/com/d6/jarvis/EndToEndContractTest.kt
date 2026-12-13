package com.d6.jarvis

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Live chain, no mocks between the parts:
 *
 *   GatewayClient (app) → pixel-agent-v2/server.py (real process) → HttpApiServer (app, real
 *   NanoHTTPD) → FakeModel, with a real PowerGuard deciding admission.
 *
 * Covers the happy path, a thermal block (gateway falls back to its rule-based reply and stops
 * hammering Jarvis), recovery once the phone cools, a wrong token, and the gateway dying.
 * Skipped when python3 is not installed.
 */
class EndToEndContractTest {

    private lateinit var jarvis: JarvisUnderTest
    private lateinit var tmp: File
    private var gateway: Process? = null
    private val gatewayPort = freePort()
    private val gatewayUrl = "http://127.0.0.1:$gatewayPort"
    private val token = "e2e-token-0123456789"
    private val runner = ToolRunner { _, _ -> "unused" }

    private fun client(key: String? = token) = GatewayClient(gatewayUrl, runner, key)

    private fun ask(text: String, key: String? = token) =
        runBlocking { client(key).chat(listOf(mapOf("role" to "user", "content" to text))) }

    private fun pythonAvailable(): Boolean = try {
        ProcessBuilder("python3", "--version").redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS)
    } catch (e: Exception) {
        false
    }

    @Before
    fun setUp() {
        assumeTrue("python3 not installed", pythonAvailable())
        tmp = Files.createTempDirectory("jarvis-e2e").toFile()
        // Short block Retry-After so recovery fits in a test; production default is 60 s.
        jarvis = JarvisUnderTest(guard = PowerGuard(PowerGuard.Limits(blockRetryAfterMs = 1_000)))
        jarvis.model.reply = { prompt -> "JARVIS:" + prompt.substringAfter("<start_of_turn>user\n").substringBefore("<end_of_turn>").trim() }

        val server = File(Contracts.repoRoot, "pixel-edge-server/pixel-agent-v2/server.py")
        assertTrue("missing $server", server.isFile)
        val pb = ProcessBuilder("python3", "-u", server.path)
            .directory(tmp)
            .redirectErrorStream(true)
            .redirectOutput(File(tmp, "gateway.log"))
        pb.environment().apply {
            put("PORT", gatewayPort.toString())
            put("BIND_HOST", "127.0.0.1")
            put("GATEWAY_TOKEN", token)
            put("GATEWAY_TOKEN_FILE", File(tmp, "no-token-file").path)
            put("GATEWAY_WAKELOCK", "0")
            put("REFLEXIVE_URL", jarvis.url)
            put("REFLEXIVE_TIMEOUT", "10")
            put("HOME", tmp.path)
        }
        gateway = pb.start()

        val deadline = System.currentTimeMillis() + 20_000
        while (!runBlocking { client().checkHealth() }) {
            if (!gateway!!.isAlive || System.currentTimeMillis() > deadline) {
                fail("gateway did not start:\n" + File(tmp, "gateway.log").readText())
            }
            Thread.sleep(100)
        }
    }

    @After
    fun tearDown() {
        gateway?.destroyForcibly()?.waitFor(10, TimeUnit.SECONDS)
        if (::jarvis.isInitialized) jarvis.close()
        if (::tmp.isInitialized) tmp.deleteRecursively()
    }

    private fun log() = File(tmp, "gateway.log").takeIf { it.exists() }?.readText().orEmpty()

    @Test
    fun `reply, thermal block, recovery, bad token and outage`() {
        // 1. Happy path: the app's question reaches the local model through the gateway.
        assertEquals(log(), "JARVIS:hello there", ask("hello there"))
        assertEquals(1, jarvis.model.generations.get())

        // 2. The phone overheats. Jarvis refuses (503 + Retry-After); the gateway answers anyway
        //    from its rule-based fallback, and its breaker stops it calling Jarvis per request.
        jarvis.sensors.setTemp(47.0)
        val hits = jarvis.admissions.get()
        repeat(5) { i ->
            val reply = ask("hot $i")
            assertTrue(reply, reply.contains("acknowledged"))
            assertFalse(reply, reply.startsWith("JARVIS:"))
        }
        assertEquals(1, jarvis.model.generations.get())
        val hotHits = jarvis.admissions.get() - hits
        assertTrue("gateway called Jarvis $hotHits times while its breaker was open", hotHits in 1..2)

        // 3. It cools below the resume threshold: local replies come back without restarting
        //    anything, once the breaker's wait (Retry-After) is over.
        jarvis.sensors.setTemp(35.0)
        val cooledAt = System.currentTimeMillis()
        var reply = ""
        while (System.currentTimeMillis() - cooledAt < 10_000) {
            reply = ask("cool again")
            if (reply.startsWith("JARVIS:")) break
            Thread.sleep(200)
        }
        assertEquals(log(), "JARVIS:cool again", reply)
        assertTrue(System.currentTimeMillis() - cooledAt < 8_000)

        // 4. A wrong token is a credentials error, not an outage, and never reaches Jarvis.
        val before = jarvis.admissions.get()
        val bad = ask("hello", key = "wrong-token-0123456789")
        assertTrue(bad, bad.startsWith("[ERROR:") && bad.contains("credentials", ignoreCase = true))
        assertEquals(before, jarvis.admissions.get())

        // 5. The gateway dies: health goes false and chat throws, so the app uses its local model.
        gateway!!.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        val c = client()
        assertFalse(runBlocking { c.checkHealth() })
        assertFalse(c.isAvailable)
        try {
            runBlocking { c.chat(listOf(mapOf("role" to "user", "content" to "anyone?"))) }
            fail("chat should throw when the gateway is down")
        } catch (e: GatewayUnavailableException) {
            // expected
        }
    }
}
