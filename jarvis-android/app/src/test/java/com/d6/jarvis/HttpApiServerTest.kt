package com.d6.jarvis

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** End to end over a real loopback socket (NanoHTTPD), with a fake model. */
class HttpApiServerTest {

    private class FakeModel : LocalModel {
        @Volatile override var isReady = true
        @Volatile override var loadError: String? = null
        @Volatile var behavior: (String) -> String = { "echo: $it" }
        val calls = AtomicInteger()
        @Volatile var lastPrompt: String? = null

        override suspend fun generate(prompt: String): String {
            calls.incrementAndGet()
            lastPrompt = prompt
            return behavior(prompt)
        }
    }

    private val model = FakeModel()
    private val loads = AtomicInteger()
    @Volatile private var loadStarts = true
    @Volatile private var admission = PowerGuard.Admission(true, 0, null)
    @Volatile private var blocked = false
    @Volatile private var diagnostics: () -> JSONObject = { JSONObject().put("uptime_ms", 1) }

    private lateinit var server: HttpApiServer
    private lateinit var base: String
    private var port = 0
    private val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    private val jsonType = "application/json".toMediaType()

    @Before
    fun setUp() {
        server = HttpApiServer(
            port = 0,
            llmEngine = model,
            diagnostics = { diagnostics() },
            onLoadModel = { loads.incrementAndGet(); loadStarts },
            admitLocal = { admission },
            localBlocked = { blocked }
        )
        server.start(5_000, false)
        port = server.listeningPort
        base = "http://127.0.0.1:$port"
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        type: String = "application/json",
        headers: Map<String, String> = emptyMap()
    ): Response {
        val rb = body?.toRequestBody(type.toMediaType())
            ?: if (method == "POST") ByteArray(0).toRequestBody(null) else null
        val req = Request.Builder().url("$base$path").method(method, rb)
        headers.forEach { (k, v) -> req.header(k, v) }
        return client.newCall(req.build()).execute()
    }

    private fun Response.json(): JSONObject = use { JSONObject(it.body!!.string()) }

    /** Raw HTTP/1.1 over a socket, for requests OkHttp will not send. Returns the status code. */
    private fun raw(request: String): Int = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 10_000
        s.getOutputStream().write(request.toByteArray())
        s.getOutputStream().flush()
        s.shutdownOutput() // EOF after the request: a short body ends early instead of hanging
        val line = s.getInputStream().bufferedReader().readLine() ?: throw IOException("no response")
        line.split(' ')[1].toInt()
    }

    // ------------------------------------------------------------------ health / routing

    @Test
    fun `health reports readiness and never sends CORS headers`() {
        val r = call("GET", "/health")
        assertEquals(200, r.code)
        assertNull(r.header("Access-Control-Allow-Origin"))
        val j = r.json()
        assertTrue(j.getBoolean("ok"))
        assertTrue(j.getBoolean("ready"))
        assertEquals(200, call("GET", "/status").use { it.code })
    }

    @Test
    fun `health survives a failing diagnostics callback`() {
        diagnostics = { throw IllegalStateException("sensor gone") }
        assertEquals(200, call("GET", "/health").use { it.code })
    }

    @Test
    fun `unknown paths are 404 and wrong methods 405`() {
        assertEquals(404, call("GET", "/nope").use { it.code })
        call("GET", "/infer").use {
            assertEquals(405, it.code)
            assertEquals("POST", it.header("Allow"))
        }
        assertEquals(405, call("GET", "/v1/chat/completions").use { it.code })
    }

    // ------------------------------------------------------------------ guard

    @Test
    fun `foreign Host is refused before any work (DNS rebinding)`() {
        val r = call("POST", "/infer", """{"prompt":"x"}""", headers = mapOf("Host" to "attacker.example:$port"))
        assertEquals(403, r.code)
        assertNull(r.header("Access-Control-Allow-Origin"))
        r.close()
        assertEquals(403, call("GET", "/health", headers = mapOf("Host" to "attacker.example")).use { it.code })
        assertEquals(0, model.calls.get())
    }

    @Test
    fun `localhost Host on a forwarded port is accepted`() {
        assertEquals(200, call("GET", "/health", headers = mapOf("Host" to "localhost:19090")).use { it.code })
    }

    @Test
    fun `cross-origin browser requests are refused (CSRF)`() {
        val r = call(
            "POST", "/infer", """{"prompt":"x"}""",
            headers = mapOf("Origin" to "https://evil.example")
        )
        assertEquals(403, r.code)
        r.close()
        assertEquals(
            403,
            call("POST", "/load-model", headers = mapOf("Sec-Fetch-Site" to "cross-site")).use { it.code }
        )
        assertEquals(0, model.calls.get())
        assertEquals(0, loads.get())
    }

    @Test
    fun `same-origin Origin is accepted`() {
        val r = call("POST", "/infer", """{"prompt":"x"}""", headers = mapOf("Origin" to "http://127.0.0.1:$port"))
        assertEquals(200, r.code)
        r.close()
    }

    @Test
    fun `form and text bodies are 415`() {
        assertEquals(415, call("POST", "/infer", """{"prompt":"x"}""", type = "text/plain").use { it.code })
        assertEquals(
            415,
            call("POST", "/v1/chat/completions", "prompt=x", type = "application/x-www-form-urlencoded").use { it.code }
        )
        assertEquals(0, model.calls.get())
    }

    @Test
    fun `oversized bodies are 413 without calling the model`() {
        val big = """{"prompt":"${"a".repeat(ApiGuard.MAX_BODY_BYTES)}"}"""
        assertEquals(413, call("POST", "/infer", big).use { it.code })
        assertEquals(0, model.calls.get())
    }

    @Test
    fun `negative or garbage Content-Length is 400, not a crash`() {
        for (len in listOf("-1", "abc")) {
            val status = raw(
                "POST /infer HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\n" +
                    "Content-Length: $len\r\nConnection: close\r\n\r\n"
            )
            assertEquals(len, 400, status)
        }
        // The server is still healthy afterwards.
        assertEquals(200, call("GET", "/health").use { it.code })
    }

    @Test
    fun `a body shorter than its Content-Length is 400`() {
        val status = raw(
            "POST /infer HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\n" +
                "Content-Length: 50\r\nConnection: close\r\n\r\n{\"prompt\":\"x\"}"
        )
        assertEquals(400, status)
        assertEquals(0, model.calls.get())
    }

    // ------------------------------------------------------------------ input validation

    @Test
    fun `infer validates its input`() {
        assertEquals(400, call("POST", "/infer", "not json").use { it.code })
        assertEquals(400, call("POST", "/infer", "[1,2]").use { it.code })
        assertEquals(400, call("POST", "/infer", """{"prompt":"   "}""").use { it.code })
        assertEquals(400, call("POST", "/infer", """{"prompt":42}""").use { it.code })
        assertEquals(400, call("POST", "/infer", "{}").use { it.code })
        assertEquals(0, model.calls.get())
    }

    @Test
    fun `chat completions validates messages instead of answering 500`() {
        fun status(body: String) = call("POST", "/v1/chat/completions", body).use { it.code }
        assertEquals(400, status("{}"))
        assertEquals(400, status("""{"messages":"hi"}"""))
        assertEquals(400, status("""{"messages":[]}"""))
        assertEquals(400, status("""{"messages":["hi"]}"""))
        assertEquals(400, status("""{"messages":[{"role":"user","content":"ok"}, 7]}"""))
        assertEquals(400, status("""{"messages":[{"role":"tool","content":"x"}]}"""))
        assertEquals(0, model.calls.get())
    }

    @Test
    fun `chat completions returns the OpenAI shape and a Gemma prompt`() {
        model.behavior = { "pong" }
        val j = call(
            "POST", "/v1/chat/completions",
            """{"messages":[{"role":"system","content":"brief"},{"role":"user","content":"ping"}]}"""
        ).json()
        assertEquals("chat.completion", j.getString("object"))
        val msg = j.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        assertEquals("assistant", msg.getString("role"))
        assertEquals("pong", msg.getString("content"))
        assertEquals(
            "<start_of_turn>user\n[System: brief]\n<end_of_turn>\n<start_of_turn>user\nping\n<end_of_turn>\n<start_of_turn>model\n",
            model.lastPrompt
        )
    }

    @Test
    fun `infer returns text`() {
        assertEquals("echo: hello", call("POST", "/infer", """{"prompt":" hello "}""").json().getString("text"))
    }

    // ------------------------------------------------------------------ availability / fallback signals

    @Test
    fun `not loaded is 503 Model not loaded (the Rust gateway matches this text)`() {
        model.isReady = false
        for (path in listOf("/infer", "/v1/chat/completions")) {
            val body = if (path == "/infer") """{"prompt":"x"}""" else """{"messages":[{"role":"user","content":"x"}]}"""
            val r = call("POST", path, body)
            assertEquals(503, r.code)
            assertTrue(r.json().getString("error").contains("Model not loaded"))
        }
    }

    @Test
    fun `unloaded mid-request is still 503 Model not loaded`() {
        model.behavior = { throw IllegalStateException("LLM not initialized") }
        val r = call("POST", "/infer", """{"prompt":"x"}""")
        assertEquals(503, r.code)
        assertEquals("Model not loaded", r.json().getString("error"))
        model.behavior = { throw InferenceClosedException() }
        assertEquals(503, call("POST", "/infer", """{"prompt":"x"}""").use { it.code })
    }

    @Test
    fun `busy model is 503 with Retry-After`() {
        model.behavior = { throw InferenceBusyException(90_000) }
        val r = call("POST", "/infer", """{"prompt":"x"}""")
        assertEquals(503, r.code)
        assertEquals("90", r.header("Retry-After"))
        r.close()
    }

    @Test
    fun `a generation past its deadline is 504`() {
        model.behavior = { throw InferenceTimeoutException(90_000) }
        val r = call("POST", "/v1/chat/completions", """{"messages":[{"role":"user","content":"x"}]}""")
        assertEquals(504, r.code)
        assertTrue(r.json().getString("error").contains("timed out"))
    }

    @Test
    fun `other inference errors are 500 without leaking native messages`() {
        model.behavior = { throw RuntimeException("/data/local/tmp/llm/model.task: SIGSEGV in libllm") }
        val r = call("POST", "/infer", """{"prompt":"x"}""")
        assertEquals(500, r.code)
        val err = r.json().getString("error")
        assertEquals("Inference failed", err)
        assertFalse(err.contains("/data"))
    }

    @Test
    fun `thermal guard refusal is 503 with Retry-After and skips the model`() {
        admission = PowerGuard.Admission(false, 30_000, "Too hot")
        val r = call("POST", "/infer", """{"prompt":"x"}""")
        assertEquals(503, r.code)
        assertEquals("30", r.header("Retry-After"))
        assertEquals("Too hot", r.json().getString("error"))
        assertEquals(0, model.calls.get())
    }

    // ------------------------------------------------------------------ /load-model

    @Test
    fun `load-model is POST only`() {
        call("GET", "/load-model").use {
            assertEquals(405, it.code)
            assertEquals("POST", it.header("Allow"))
        }
        assertEquals(0, loads.get())
    }

    @Test
    fun `load-model starts once and reports an in-progress load`() {
        model.isReady = false
        val first = call("POST", "/load-model")
        assertEquals(202, first.code)
        assertTrue(first.json().getString("message").contains("started"))
        loadStarts = false
        val second = call("POST", "/load-model")
        assertEquals(202, second.code)
        assertTrue(second.json().getString("message").contains("already in progress"))
        assertEquals(2, loads.get())
    }

    @Test
    fun `load-model when loaded is 200 and when blocked is 503`() {
        assertEquals(200, call("POST", "/load-model").use { it.code })
        model.isReady = false
        blocked = true
        call("POST", "/load-model").use {
            assertEquals(503, it.code)
            assertEquals("60", it.header("Retry-After"))
        }
        assertEquals(0, loads.get())
    }

    @Test
    fun `load-model accepts an empty JSON body`() {
        model.isReady = false
        assertEquals(202, call("POST", "/load-model", "{}").use { it.code })
    }
}
