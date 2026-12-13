package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject

/**
 * Validation for request bodies on Jarvis's local API, before anything reaches the model.
 *
 * Android's org.json parses recursively with no depth limit: about 10,000 nested `[` (20 KB,
 * far under the 1 MiB body cap) throw StackOverflowError, an Error that `catch (e: Exception)`
 * misses, so it reached the request thread's default handler and killed the app. [parseObject]
 * checks the nesting depth first, without recursion.
 */
object ChatRequest {

    /** OpenAI chat bodies nest about 5 deep; tool schemas a little more. */
    const val MAX_JSON_DEPTH = 32

    /**
     * The model's whole context is LlmEngine.MAX_TOKENS (512) tokens, so a megabyte of text can
     * never be answered; tokenizing it would still hold the single model slot. Refused up front.
     */
    const val MAX_PROMPT_CHARS = 32_000

    class Invalid(val status: Int, message: String) : Exception(message)

    /** Deepest `{`/`[` nesting in [text], ignoring brackets inside strings. Linear, no recursion. */
    fun nestingDepth(text: String): Int {
        var depth = 0
        var max = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > max) max = depth
                }
                '}', ']' -> if (depth > 0) depth--
            }
        }
        return max
    }

    /** Parses a request body that must be a JSON object. */
    fun parseObject(body: String): JSONObject {
        if (nestingDepth(body) > MAX_JSON_DEPTH) {
            throw Invalid(400, "JSON nested deeper than $MAX_JSON_DEPTH levels")
        }
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            throw Invalid(400, "Invalid JSON")
        } catch (e: StackOverflowError) {
            throw Invalid(400, "Invalid JSON") // belt and braces: the depth check should stop this
        }
    }

    /**
     * OpenAI `messages` -> (role, text) pairs for the prompt. Each entry must be an object with a
     * known role; content is a string, an array of `{"text": …}` parts, or null (an assistant
     * turn that only made tool calls). `developer` counts as `system`; `tool` results are left
     * out (the local model has no tools). There must be some user text.
     */
    fun messages(json: JSONObject): List<Pair<String, String>> {
        val raw = json.opt("messages") as? JSONArray ?: throw Invalid(400, "Missing 'messages'")
        if (raw.length() == 0) throw Invalid(400, "Empty messages")
        val out = mutableListOf<Pair<String, String>>()
        var chars = 0
        for (i in 0 until raw.length()) {
            val msg = raw.opt(i) as? JSONObject ?: throw Invalid(400, "messages[$i] must be an object")
            val role = when (val r = msg.opt("role")) {
                null, JSONObject.NULL -> "user"
                "system", "developer" -> "system"
                "user", "assistant" -> r as String
                "tool" -> continue
                else -> throw Invalid(400, "messages[$i].role must be system, user or assistant")
            }
            val text = contentText(msg.opt("content")) ?: throw Invalid(400, "messages[$i].content must be a string or text parts")
            chars += text.length
            if (chars > MAX_PROMPT_CHARS) throw Invalid(413, "Messages longer than $MAX_PROMPT_CHARS characters")
            out += role to text
        }
        if (out.none { it.first == "user" && it.second.isNotBlank() }) throw Invalid(400, "No user message text")
        return out
    }

    /** `/infer` body: a non-blank string `prompt` within the prompt cap. */
    fun prompt(json: JSONObject): String {
        val prompt = (json.opt("prompt") as? String)?.trim().orEmpty()
        if (prompt.isEmpty()) throw Invalid(400, "Missing 'prompt'")
        if (prompt.length > MAX_PROMPT_CHARS) throw Invalid(413, "Prompt longer than $MAX_PROMPT_CHARS characters")
        return prompt
    }

    private fun contentText(content: Any?): String? = when (content) {
        null, JSONObject.NULL -> ""
        is String -> content
        is JSONArray -> {
            val parts = (0 until content.length()).map { content.opt(it) }
            if (parts.any { it !is JSONObject }) {
                null
            } else {
                parts.mapNotNull { (it as JSONObject).opt("text") as? String }.joinToString(" ")
            }
        }
        else -> null
    }
}
