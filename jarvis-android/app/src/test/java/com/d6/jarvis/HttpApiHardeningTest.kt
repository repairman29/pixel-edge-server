package com.d6.jarvis

import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hostile and malformed traffic against the real HttpApiServer (NanoHTTPD on loopback): body
 * DoS, malformed payloads, concurrent requests and clients that hang up.
 */
class HttpApiHardeningTest {

    private val chat = "/v1/chat/completions"

    /** One request on its own socket; reads until the server closes or [timeoutMs] passes. */
    private fun raw(port: Int, request: ByteArray, timeoutMs: Int = 10_000): Pair<Int, String> =
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = timeoutMs
            s.getOutputStream().apply { write(request); flush() }
            val text = readAll(s.getInputStream())
            val status = text.substringAfter(' ', "").substringBefore(' ').toIntOrNull() ?: -1
            status to text.substringAfter("\r\n\r\n", "")
        }

    private fun readAll(input: InputStream): String {
        val out = StringBuilder()
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.append(String(buf, 0, n))
            }
        } catch (e: java.net.SocketTimeoutException) {
            out.append("<timeout>")
        } catch (e: java.net.SocketException) {
            out.append("<reset>")
        }
        return out.toString()
    }

    private fun post(port: Int, body: ByteArray, path: String = chat): ByteArray =
        ("POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray() + body

    private fun chatBody(vararg messages: String) = "{\"messages\":[${messages.joinToString(",")}]}"

    // --- malformed payloads ---------------------------------------------------------------

    @Test
    fun `deeply nested json is refused before the parser recurses`() {
        // Android's org.json overflows the stack at about 10,000 levels (20 KB of '['); the
        // StackOverflowError killed the app. The JVM's org.json has its own limit, so the error
        // text proves our depth check answered, not the parser.
        JarvisUnderTest().use { j ->
            for (depth in listOf(ChatRequest.MAX_JSON_DEPTH + 1, 10_000, 400_000)) {
                val body = "{\"messages\":" + "[".repeat(depth) + "]".repeat(depth) + "}"
                val (status, resp) = raw(j.port, post(j.port, body.toByteArray()))
                assertEquals("depth $depth: $resp", 400, status)
                assertTrue(resp, JSONObject(resp).getString("error").contains("nested deeper"))
            }
            val (status, _) = raw(j.port, post(j.port, "{\"prompt\":${"[".repeat(5_000)}}".toByteArray(), "/infer"))
            assertEquals(400, status)
            assertEquals(0, j.fake.generations.get())
            assertEquals(200, httpGet("${j.url}/health").status)
        }
    }

    @Test
    fun `nesting depth ignores brackets inside strings`() {
        assertEquals(2, ChatRequest.nestingDepth("""{"a":["[[[[{{{{"]}"""))
        assertEquals(2, ChatRequest.nestingDepth("""{"a":["\"[[[[\\"]}"""))
        assertEquals(0, ChatRequest.nestingDepth("\"{\""))
        assertEquals(ChatRequest.MAX_JSON_DEPTH, ChatRequest.nestingDepth("[".repeat(32) + "]".repeat(32)))
        // A realistic OpenAI request with a tool schema is far inside the limit.
        val req = Contracts.load("gateway_chat.json").getJSONObject("request").toString()
        assertTrue(ChatRequest.nestingDepth(req) < 10)
    }

    @Test
    fun `malformed messages get a 400 with a reason, never a dropped connection`() {
        val cases = mapOf(
            "\"hi\"" to "must be an object",
            "null" to "must be an object",
            "1" to "must be an object",
            "[]" to "must be an object",
            """{"role":"wizard","content":"hi"}""" to "role must be",
            """{"role":5,"content":"hi"}""" to "role must be",
            """{"role":"user","content":5}""" to "content must be",
            """{"role":"user","content":{"text":"hi"}}""" to "content must be",
            """{"role":"user","content":["hi"]}""" to "content must be",
            """{"role":"user","content":"   "}""" to "No user message text",
            """{"role":"system","content":"only a system prompt"}""" to "No user message text"
        )
        JarvisUnderTest().use { j ->
            for ((message, why) in cases) {
                val r = httpPost(j.url + chat, chatBody(message))
                assertEquals(message, 400, r.status)
                assertTrue("$message -> ${r.body}", r.json.getString("error").contains(why))
            }
            for (body in listOf("{}", """{"messages":"hi"}""", """{"messages":{}}""", """{"messages":[]}""", "[]", "", "nope")) {
                assertEquals(body, 400, httpPost(j.url + chat, body).status)
            }
            assertEquals(0, j.fake.generations.get())
            assertEquals(0, j.admissions.get()) // nothing malformed reaches the thermal guard
        }
    }

    @Test
    fun `openai message shapes are read correctly`() {
        JarvisUnderTest().use { j ->
            var prompt = ""
            j.fake.reply = { p -> prompt = p; "ok" }
            val r = httpPost(
                j.url + chat,
                chatBody(
                    """{"role":"developer","content":"be brief"}""",
                    """{"role":"user","content":[{"type":"text","text":"part one"},{"type":"image_url","image_url":{"url":"x"}},{"type":"text","text":"part two"}]}""",
                    """{"role":"assistant","content":null,"tool_calls":[]}""",
                    """{"role":"tool","tool_call_id":"c1","content":"tool output"}""",
                    """{"content":"no role means user"}"""
                )
            )
            assertEquals(r.body, 200, r.status)
            assertTrue(prompt, prompt.contains("[System: be brief]"))
            assertTrue(prompt, prompt.contains("part one part two"))
            assertTrue(prompt, prompt.contains("no role means user"))
            assertTrue(prompt, !prompt.contains("tool output") && !prompt.contains("image_url"))
        }
    }

    @Test
    fun `oversized prompts are 413 before the model is touched`() {
        JarvisUnderTest().use { j ->
            val long = "x".repeat(ChatRequest.MAX_PROMPT_CHARS + 1)
            val r = httpPost(j.url + chat, chatBody(JSONObject().put("role", "user").put("content", long).toString()))
            assertEquals(413, r.status)
            // Split across messages counts too.
            val half = "y".repeat(ChatRequest.MAX_PROMPT_CHARS / 2 + 1)
            val m = JSONObject().put("role", "user").put("content", half).toString()
            assertEquals(413, httpPost(j.url + chat, chatBody(m, m)).status)
            assertEquals(413, httpPost("${j.url}/infer", JSONObject().put("prompt", long).toString()).status)
            // /infer needs a string prompt.
            assertEquals(400, httpPost("${j.url}/infer", """{"prompt":["hi"]}""").status)
            assertEquals(400, httpPost("${j.url}/infer", """{"prompt":"  "}""").status)
            assertEquals(0, j.fake.generations.get())
            assertEquals(200, httpPost("${j.url}/infer", """{"prompt":"hi"}""").status)
        }
    }

    // --- body DoS ---------------------------------------------------------------------------

    @Test
    fun `a body without content-length is 411 and the connection is closed`() {
        JarvisUnderTest().use { j ->
            val chunk = """{"messages":[{"role":"user","content":"hi"}]}"""
            // Two requests on one connection: the chunked one, then a pipelined GET. The chunk
            // bytes must not be parsed as a request; the server closes after the 411.
            val req = ("POST $chat HTTP/1.1\r\nHost: 127.0.0.1:${j.port}\r\nContent-Type: application/json\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n${Integer.toHexString(chunk.length)}\r\n$chunk\r\n0\r\n\r\n" +
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:${j.port}\r\n\r\n").toByteArray()
            val (status, resp) = raw(j.port, req, timeoutMs = 3_000)
            assertEquals(resp, 411, status)
            assertTrue("connection kept open: $resp", !resp.endsWith("<timeout>"))
            assertTrue(resp, !resp.contains("HTTP/1.1 400"))
            assertEquals(0, j.fake.generations.get())
        }
    }

    @Test
    fun `a huge declared length is refused without reading it`() {
        JarvisUnderTest().use { j ->
            val req = ("POST $chat HTTP/1.1\r\nHost: 127.0.0.1:${j.port}\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${10L * 1024 * 1024 * 1024}\r\n\r\n{").toByteArray()
            val started = System.nanoTime()
            val (status, _) = raw(j.port, req, timeoutMs = 3_000)
            assertEquals(413, status)
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
        }
    }

    @Test
    fun `idle connection flood is capped and the server recovers`() {
        val cap = 4
        JarvisUnderTest(maxConnections = cap).use { j ->
            val sockets = (1..60).map { Socket("127.0.0.1", j.port) } // connect, send nothing
            try {
                Thread.sleep(300)
                val threads = Thread.getAllStackTraces().keys.count {
                    it.isAlive && it.name.startsWith(BoundedAsyncRunner.THREAD_PREFIX)
                }
                assertTrue("$threads request threads for 60 idle connections", threads <= cap)
                assertTrue(j.connections.active <= cap)
                assertTrue(j.connections.rejected.get() >= 60 - cap)
            } finally {
                sockets.forEach { it.close() }
            }
            // Slots free up once the idle sockets go away.
            val deadline = System.currentTimeMillis() + 10_000
            while (j.connections.active > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertEquals(0, j.connections.active)
            assertEquals(200, httpGet("${j.url}/health").status)
        }
    }

    @Test
    fun `an Error on a request thread closes that connection and nothing else`() {
        JarvisUnderTest().use { j ->
            j.fake.failure = StackOverflowError("hostile")
            val (status, resp) = raw(j.port, post(j.port, chatBody("""{"role":"user","content":"hi"}""").toByteArray()), 5_000)
            assertEquals("expected the connection to be closed, got: $resp", -1, status)
            assertTrue(resp, !resp.endsWith("<timeout>"))
            val deadline = System.currentTimeMillis() + 5_000
            while (j.connections.active > 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(0, j.connections.active)
            j.fake.failure = null
            assertEquals(200, httpPost(j.url + chat, chatBody("""{"role":"user","content":"hi"}""")).status)
        }
    }

    // --- concurrency and cancellation -----------------------------------------------------------

    /** A LocalModel backed by a real ModelSlot, like LlmEngine, with a slow fake generation. */
    private class SlotModel(queueMs: Long, genMs: Long, val workMs: Long) : LocalModel {
        val slot = ModelSlot<String>(closeModel = {}, queueTimeoutMs = queueMs, generationTimeoutMs = genMs)
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val completed = AtomicInteger()
        override val isReady get() = slot.isLoaded
        override val isLoading get() = slot.isLoading
        override val loadError: String? = null
        override suspend fun generate(prompt: String): String = slot.run { name ->
            val now = running.incrementAndGet()
            maxRunning.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                delay(workMs)
                completed.incrementAndGet()
                "$name: done"
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private fun slotModel(queueMs: Long, genMs: Long, workMs: Long) =
        SlotModel(queueMs, genMs, workMs).also { kotlinx.coroutines.runBlocking { it.slot.load { "model" } } }

    @Test
    fun `concurrent requests are serialized and the overflow gets 503 with retry-after`() {
        val model = slotModel(queueMs = 300, genMs = 5_000, workMs = 400)
        JarvisUnderTest(model = model).use { j ->
            val pool = Executors.newFixedThreadPool(8)
            try {
                val body = chatBody("""{"role":"user","content":"hi"}""")
                val results = pool.invokeAll(List(8) { Callable { httpPost(j.url + chat, body) } }).map { it.get() }
                val statuses = results.map { it.status }
                assertTrue(statuses.toString(), statuses.all { it == 200 || it == 503 })
                assertTrue(statuses.toString(), statuses.count { it == 200 } >= 1)
                assertTrue(statuses.toString(), statuses.count { it == 503 } >= 1)
                results.filter { it.status == 503 }.forEach {
                    assertEquals("1", it.headers["Retry-After"])
                    assertTrue(it.body, it.json.getString("error").contains("busy"))
                }
                assertEquals(1, model.maxRunning.get())
                assertEquals(statuses.count { it == 200 }, model.completed.get())
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `a client that hangs up mid-generation does not wedge the model`() {
        val model = slotModel(queueMs = 5_000, genMs = 5_000, workMs = 600)
        JarvisUnderTest(model = model).use { j ->
            val impatient = OkHttpClient.Builder().readTimeout(100, TimeUnit.MILLISECONDS).build()
            val body = chatBody("""{"role":"user","content":"hi"}""")
            repeat(3) {
                val call = impatient.newCall(
                    okhttp3.Request.Builder().url(j.url + chat)
                        .post(body.toByteArray().toRequestBody(null))
                        .header("Content-Type", "application/json").build()
                )
                try {
                    call.execute().close()
                } catch (e: java.io.IOException) {
                    // expected: gave up after 100 ms
                }
            }
            // The abandoned generations still run one at a time and finish; the next caller
            // queues behind them and is answered.
            val r = httpPost(j.url + chat, body)
            assertEquals(r.body, 200, r.status)
            assertEquals(1, model.maxRunning.get())
            assertEquals(4, model.completed.get())
            assertTrue(!model.slot.isBusy)
        }
    }

    @Test
    fun `a request refused as busy does not use up the throttle cooldown`() {
        val sensors = FakeSensors().apply { setTemp(41.0) } // throttle
        JarvisUnderTest(sensors = sensors).use { j ->
            val body = chatBody("""{"role":"user","content":"hi"}""")
            j.fake.failure = ModelBusyException(30_000)
            assertEquals(503, httpPost(j.url + chat, body).status)
            j.fake.failure = null
            sensors.nowMs = 1_000 // well inside the 20 s cooldown
            val r = httpPost(j.url + chat, body)
            assertEquals("busy refusal consumed the throttle slot: ${r.body}", 200, r.status)
            // A real generation does start the cooldown.
            sensors.nowMs = 2_000
            assertTrue(httpPost(j.url + chat, body).json.getString("error").contains("throttled"))
        }
    }
}
