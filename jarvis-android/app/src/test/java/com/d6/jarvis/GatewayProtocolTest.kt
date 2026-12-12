package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayProtocolTest {

    private fun response(message: JSONObject) =
        JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message)))

    @Test
    fun `null content is not turned into the string null`() {
        val turn = GatewayProtocol.parseResponse(
            response(JSONObject().put("role", "assistant").put("content", JSONObject.NULL))
        )
        assertEquals(GatewayProtocol.Turn.Final("[No response]"), turn)
    }

    @Test
    fun `plain answer is final`() {
        val turn = GatewayProtocol.parseResponse(response(JSONObject().put("content", "hi")))
        assertEquals(GatewayProtocol.Turn.Final("hi"), turn)
    }

    @Test
    fun `tool calls keep the assistant message with tool_calls`() {
        val calls = JSONArray().put(
            JSONObject().put("id", "call_1").put("type", "function").put(
                "function", JSONObject().put("name", "shell").put("arguments", "{\"command\":\"ls\"}")
            )
        )
        val turn = GatewayProtocol.parseResponse(
            response(JSONObject().put("role", "assistant").put("content", JSONObject.NULL).put("tool_calls", calls))
        ) as GatewayProtocol.Turn.ToolCalls

        assertEquals(listOf(GatewayProtocol.ToolCall("call_1", "shell", "{\"command\":\"ls\"}")), turn.calls)
        assertEquals("assistant", turn.assistantMessage.getString("role"))
        assertTrue(turn.assistantMessage.isNull("content"))
        assertEquals("call_1", turn.assistantMessage.getJSONArray("tool_calls").getJSONObject(0).getString("id"))
    }

    @Test
    fun `missing or null arguments become an empty object`() {
        val calls = JSONArray().put(
            JSONObject().put("id", "c").put("function", JSONObject().put("name", "pwd").put("arguments", JSONObject.NULL))
        )
        val turn = GatewayProtocol.parseResponse(response(JSONObject().put("tool_calls", calls)))
            as GatewayProtocol.Turn.ToolCalls
        assertEquals("{}", turn.calls.single().arguments)
    }

    @Test
    fun `empty tool_calls array is treated as a final answer`() {
        val turn = GatewayProtocol.parseResponse(
            response(JSONObject().put("content", "done").put("tool_calls", JSONArray()))
        )
        assertEquals(GatewayProtocol.Turn.Final("done"), turn)
    }

    @Test
    fun `empty choices is an error not a crash`() {
        val turn = GatewayProtocol.parseResponse(JSONObject().put("choices", JSONArray()))
        assertTrue(turn is GatewayProtocol.Turn.Error)
    }

    @Test
    fun `openai style error object is surfaced`() {
        val turn = GatewayProtocol.parseResponse(
            JSONObject().put("error", JSONObject().put("message", "model overloaded"))
        )
        assertEquals(GatewayProtocol.Turn.Error("model overloaded"), turn)
    }

    @Test
    fun `tool result message carries tool_call_id`() {
        val msg = GatewayProtocol.toolResultMessage("call_9", "ok")
        assertEquals("tool", msg.getString("role"))
        assertEquals("call_9", msg.getString("tool_call_id"))
        assertEquals("ok", msg.getString("content"))
    }

    @Test
    fun `request omits tools when none are given`() {
        val req = GatewayProtocol.buildRequest(listOf(GatewayProtocol.message("user", "x")), null, 10, 0.5)
        assertFalse(req.has("tools"))
        assertFalse(req.has("tool_choice"))
        val withEmpty = GatewayProtocol.buildRequest(emptyList(), emptyList(), 10, 0.5)
        assertFalse(withEmpty.has("tools"))
    }

    @Test
    fun `request includes tools when given`() {
        val tools = listOf(mapOf<String, Any>("type" to "function", "function" to mapOf("name" to "shell")))
        val req = GatewayProtocol.buildRequest(emptyList(), tools, 10, 0.5)
        assertEquals("auto", req.getString("tool_choice"))
        assertEquals("shell", req.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name"))
    }
}
