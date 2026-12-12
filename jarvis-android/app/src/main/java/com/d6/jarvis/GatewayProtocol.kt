package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure (Android-free) helpers for the OpenAI-compatible chat protocol the
 * gateway speaks. Kept separate from [GatewayClient] so the wire format can be
 * unit-tested on the JVM.
 */
object GatewayProtocol {

    /** One tool call the model asked for. */
    data class ToolCall(val id: String, val name: String, val arguments: String)

    /** What a single /v1/chat/completions response means for the chat loop. */
    sealed class Turn {
        /** The model answered; we're done. */
        data class Final(val text: String) : Turn()

        /**
         * The model wants tools run. [assistantMessage] must be appended to the
         * conversation verbatim (including `tool_calls`) before the tool results,
         * or OpenAI-compatible servers reject the follow-up request.
         */
        data class ToolCalls(val assistantMessage: JSONObject, val calls: List<ToolCall>) : Turn()

        /** The response carried an error or could not be understood. */
        data class Error(val message: String) : Turn()
    }

    fun message(role: String, content: String): JSONObject =
        JSONObject().put("role", role).put("content", content)

    fun toolResultMessage(toolCallId: String, content: String): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", toolCallId)
            .put("content", content)

    fun buildRequest(
        messages: List<JSONObject>,
        tools: List<Map<String, Any>>?,
        maxTokens: Int,
        temperature: Double
    ): JSONObject = JSONObject().apply {
        put("model", "auto") // gateway handles model selection
        put("messages", JSONArray(messages))
        put("max_tokens", maxTokens)
        put("temperature", temperature)
        if (!tools.isNullOrEmpty()) {
            put("tools", JSONArray(tools))
            put("tool_choice", "auto")
        }
    }

    /**
     * `content` is frequently JSON `null` when the model makes tool calls.
     * `optString` would turn that into the literal string "null".
     */
    fun contentOf(message: JSONObject): String =
        if (message.isNull("content")) "" else message.optString("content", "")

    fun parseResponse(response: JSONObject): Turn {
        if (response.has("error") && !response.isNull("error")) {
            val err = response.get("error")
            val text = if (err is JSONObject) err.optString("message", err.toString()) else err.toString()
            return Turn.Error(text)
        }

        val choices = response.optJSONArray("choices")
        if (choices == null || choices.length() == 0) {
            return Turn.Error("Unexpected response format (no choices)")
        }
        val message = choices.optJSONObject(0)?.optJSONObject("message")
            ?: return Turn.Error("Unexpected response format (no message)")

        val rawCalls = message.optJSONArray("tool_calls")
        if (rawCalls != null && rawCalls.length() > 0) {
            val calls = mutableListOf<ToolCall>()
            for (i in 0 until rawCalls.length()) {
                val call = rawCalls.optJSONObject(i) ?: continue
                val fn = call.optJSONObject("function") ?: continue
                val name = fn.optString("name", "")
                if (name.isEmpty()) continue
                val args = if (fn.isNull("arguments")) "{}" else fn.optString("arguments", "{}")
                calls.add(ToolCall(call.optString("id", "call_$i"), name, args.ifBlank { "{}" }))
            }
            if (calls.isNotEmpty()) {
                val assistant = JSONObject()
                    .put("role", "assistant")
                    .put("content", if (message.isNull("content")) JSONObject.NULL else contentOf(message))
                    .put("tool_calls", rawCalls)
                return Turn.ToolCalls(assistant, calls)
            }
        }

        val text = contentOf(message)
        return Turn.Final(text.ifEmpty { "[No response]" })
    }
}
