package com.d6.jarvis

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

class GatewayClientTest {

    private lateinit var server: MockWebServer
    private val toolsRun = mutableListOf<Pair<String, String>>()
    private val runner = ToolRunner { name, args -> toolsRun += name to args.toString(); "tool-output" }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(apiKey: String? = null) =
        GatewayClient(server.url("").toString().trimEnd('/'), runner, apiKey)

    private fun completion(message: JSONObject) = MockResponse().setBody(
        JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message))).toString()
    )

    private val userMsg = listOf(mapOf("role" to "user", "content" to "list files"))

    @Test
    fun `tool loop sends assistant tool_calls and tool_call_id back`() = runBlocking {
        val toolCalls = JSONArray().put(
            JSONObject().put("id", "call_abc").put("type", "function")
                .put("function", JSONObject().put("name", "shell").put("arguments", "{\"command\":\"ls\"}"))
        )
        server.enqueue(completion(JSONObject().put("role", "assistant").put("content", JSONObject.NULL).put("tool_calls", toolCalls)))
        server.enqueue(completion(JSONObject().put("role", "assistant").put("content", "here you go")))

        val reply = client().chat(userMsg, tools = null)

        assertEquals("here you go", reply)
        assertEquals(listOf("shell" to "{\"command\":\"ls\"}"), toolsRun)

        server.takeRequest()
        val second = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
        assertEquals(3, second.length())
        val assistant = second.getJSONObject(1)
        assertEquals("assistant", assistant.getString("role"))
        assertEquals("call_abc", assistant.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
        val tool = second.getJSONObject(2)
        assertEquals("tool", tool.getString("role"))
        assertEquals("call_abc", tool.getString("tool_call_id"))
        assertEquals("tool-output", tool.getString("content"))
    }

    @Test
    fun `invalid tool arguments are reported to the model, not thrown`() = runBlocking {
        val toolCalls = JSONArray().put(
            JSONObject().put("id", "c1").put("function", JSONObject().put("name", "shell").put("arguments", "not json"))
        )
        server.enqueue(completion(JSONObject().put("tool_calls", toolCalls)))
        server.enqueue(completion(JSONObject().put("content", "ok")))

        assertEquals("ok", client().chat(userMsg))
        assertTrue(toolsRun.isEmpty())
        server.takeRequest()
        val toolMsg = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").getJSONObject(2)
        assertTrue(toolMsg.getString("content").contains("not valid JSON"))
    }

    @Test
    fun `unreachable gateway throws and marks unavailable`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort } // nothing listening
        val c = GatewayClient("http://127.0.0.1:$port", runner)
        try {
            c.chat(userMsg)
            fail("expected GatewayUnavailableException")
        } catch (e: GatewayUnavailableException) {
            // expected
        }
        assertFalse(c.isAvailable)
        assertEquals(1, c.consecutiveFailures)
        assertTrue(c.lastError!!.startsWith("chat:"))
    }

    @Test
    fun `dropped connection mid-request throws GatewayUnavailableException`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200)) // health
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val c = client()
        assertTrue(c.checkHealth())
        try {
            c.chat(userMsg)
            fail("expected GatewayUnavailableException")
        } catch (e: GatewayUnavailableException) {
            // expected
        }
        assertFalse(c.isAvailable)
    }

    @Test
    fun `503 from gateway is treated as unavailable`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        val c = client()
        try {
            c.chat(userMsg)
            fail("expected GatewayUnavailableException")
        } catch (e: GatewayUnavailableException) {
            assertTrue(e.message!!.contains("503"))
        }
        assertFalse(c.isAvailable)
    }

    @Test
    fun `401 is an error message but the gateway stays available`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200)) // health
        server.enqueue(MockResponse().setResponseCode(401))
        val c = client()
        assertTrue(c.checkHealth())
        val reply = c.chat(userMsg)
        assertTrue(reply, reply.contains("credentials"))
        assertTrue(c.isAvailable)
    }

    @Test
    fun `health check recovers after failures and resets counters`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(200))
        val c = client()
        assertFalse(c.checkHealth())
        assertFalse(c.checkHealth())
        assertEquals(2, c.consecutiveFailures)
        assertEquals("health HTTP 500", c.lastError)
        assertTrue(c.checkHealth())
        assertEquals(0, c.consecutiveFailures)
        assertNull(c.lastError)
        assertTrue(c.lastOkAtMs != null)
    }

    @Test
    fun `bearer token is sent on health and chat`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(completion(JSONObject().put("content", "x")))
        val c = client(apiKey = "s3cret")
        c.checkHealth()
        c.chat(userMsg)
        assertEquals("Bearer s3cret", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer s3cret", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `token that is not a valid header value is never sent and does not crash`() = runBlocking {
        // OkHttp throws IllegalArgumentException on a header value with a newline; a token
        // pasted with an embedded line break must not take the request path down.
        server.enqueue(MockResponse().setResponseCode(200))
        val c = client(apiKey = "abc\ndef")
        assertTrue(c.tokenRejected)
        assertFalse(c.hasToken)
        assertTrue(c.checkHealth())
        assertNull(server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `401 tells the user where to get the token`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(401))
        val c = client(apiKey = "wrong")
        c.checkHealth()
        val reply = c.chat(userMsg)
        assertTrue(reply, reply.contains("pixel-gateway/token"))
        assertTrue(c.lastError!!.contains("GATEWAY TOKEN"))
    }

    @Test
    fun `default base url is the python gateway port`() {
        val c = GatewayClient(toolRunner = runner)
        assertEquals("http://127.0.0.1:18790", c.url)
    }

    @Test
    fun `diagnostics never include the api key`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))
        val c = client(apiKey = "s3cret")
        c.checkHealth()
        val d = c.diagnostics()
        assertFalse(d.toString().contains("s3cret"))
        assertTrue(d.getBoolean("auth_configured"))
        assertTrue(d.getBoolean("available"))
        assertEquals(0, d.getInt("consecutive_failures"))
    }

    @Test
    fun `chat stops after max iterations of tool calls`() = runBlocking {
        val toolCalls = JSONArray().put(
            JSONObject().put("id", "c").put("function", JSONObject().put("name", "pwd").put("arguments", "{}"))
        )
        repeat(2) { server.enqueue(completion(JSONObject().put("tool_calls", toolCalls))) }
        val reply = client().chat(userMsg, maxIterations = 2)
        assertTrue(reply.contains("Max iterations"))
        assertEquals(2, toolsRun.size)
    }
}
