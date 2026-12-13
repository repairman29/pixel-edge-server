package com.d6.jarvis

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Consumer side of contracts/gateway_chat.json: what GatewayClient sends, and what it does with
 * each kind of answer. server.py and the Rust gateway test the producer side of the same fixture.
 */
class GatewayChatContractTest {

    private val contract = Contracts.load("gateway_chat.json")
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun client(token: String? = "tok") =
        GatewayClient(server.url("").toString().trimEnd('/'), { _, _ -> "unused" }, token)

    private val messages = listOf(
        mapOf("role" to "system", "content" to "You are Jarvis."),
        mapOf("role" to "user", "content" to "ping")
    )

    /** A response with only the fields the contract promises, filled from `fixed`. */
    private fun minimalResponse(content: String): JSONObject {
        val r = JSONObject()
            .put("id", "chatcmpl-1").put("created", 1).put("model", "pixel-agent-v2")
            .put("object", "chat.completion")
            .put("choices", org.json.JSONArray().put(
                JSONObject().put("index", 0).put("finish_reason", "stop")
                    .put("message", JSONObject().put("role", "assistant").put("content", content))
            ))
        val response = contract.getJSONObject("response")
        val required = response.getJSONArray("required_paths")
        for (i in 0 until required.length()) assertTrue(required.getString(i), Contracts.path(r, required.getString(i)) != null)
        val fixed = response.getJSONObject("fixed")
        for (k in fixed.keys()) assertEquals(k, fixed.get(k), Contracts.path(r, k))
        return r
    }

    @Test
    fun `the request GatewayClient sends is the contract request`() = runBlocking {
        server.enqueue(MockResponse().setBody(minimalResponse("pong").toString()))
        val c = client()
        val reply = c.chat(messages, tools = c.getTools().take(1))
        assertEquals("pong", reply)

        val sent = server.takeRequest()
        val chat = contract.getJSONObject("chat")
        assertEquals(chat.getString("method"), sent.method)
        assertEquals(chat.getString("path"), sent.path)
        val auth = contract.getJSONObject("auth")
        assertEquals("${auth.getString("scheme")} tok", sent.getHeader(auth.getString("header")))
        val body = JSONObject(sent.body.readUtf8())
        val expected = contract.getJSONObject("request")
        assertTrue("expected $expected\nactual   $body", expected.similar(body))
    }

    @Test
    fun `health probe matches the contract`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
        assertTrue(client(token = null).checkHealth())
        val sent = server.takeRequest()
        val health = contract.getJSONObject("health")
        assertEquals(health.getString("method"), sent.method)
        assertEquals(health.getString("path"), sent.path)
    }

    @Test
    fun `a response with only the contract fields is a final answer`() {
        val turn = GatewayProtocol.parseResponse(minimalResponse("hello"))
        assertEquals(GatewayProtocol.Turn.Final("hello"), turn)
    }

    @Test
    fun `unavailable statuses throw so the app falls back to the local model`() = runBlocking {
        val statuses = contract.getJSONArray("unavailable_statuses")
        for (i in 0 until statuses.length()) {
            val code = statuses.getInt(i)
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"down"}}"""))
            try {
                client().chat(messages)
                fail("HTTP $code should throw")
            } catch (e: GatewayUnavailableException) {
                assertTrue(e.message!!.contains("$code"))
            }
        }
    }

    @Test
    fun `unauthorized is reported as a credentials problem, not an outage`() = runBlocking {
        val code = contract.getJSONObject("auth").getInt("unauthorized_status")
        server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"unauthorized"}"""))
        val c = client(token = "wrong")
        val reply = c.chat(messages)
        assertTrue(reply, reply.startsWith("[ERROR:") && reply.contains("credentials", ignoreCase = true))
    }
}
