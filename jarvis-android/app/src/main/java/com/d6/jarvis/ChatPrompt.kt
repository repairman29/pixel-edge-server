package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject

/** What [HttpApiServer] needs from the on-device model ([LlmEngine] on the phone, a fake in tests). */
interface LocalModel {
    val isReady: Boolean
    val loadError: String?

    /**
     * Generates a reply. Throws [InferenceBusyException] / [InferenceTimeoutException] /
     * [InferenceClosedException] (see [LocalInferenceGate]) or [IllegalStateException] when no
     * model is loaded.
     */
    suspend fun generate(prompt: String): String
}

/** Builds Gemma-instruct prompts from OpenAI-style chat messages. Pure, so it is unit-tested. */
object ChatPrompt {
    private val KNOWN_ROLES = setOf("system", "user", "assistant")

    /** Gemma's turn markers. Stripped from message text so a message cannot forge a model turn. */
    private val TURN_MARKERS = Regex("<(start|end)_of_turn>", RegexOption.IGNORE_CASE)

    fun sanitize(content: String): String = TURN_MARKERS.replace(content, "")

    /**
     * Gemma chat prompt for [messages] (role to content). Unknown roles and blank messages are
     * skipped; returns null when nothing usable is left (the API answers 400 instead of running
     * the model on an empty prompt).
     */
    fun build(messages: List<Pair<String, String>>): String? {
        val sb = StringBuilder()
        var turns = 0
        for ((rawRole, rawContent) in messages) {
            val role = rawRole.trim().lowercase()
            val content = sanitize(rawContent).trim()
            if (role !in KNOWN_ROLES || content.isEmpty()) continue
            when (role) {
                "system" -> sb.append("<start_of_turn>user\n[System: $content]\n<end_of_turn>\n")
                "user" -> sb.append("<start_of_turn>user\n$content\n<end_of_turn>\n")
                "assistant" -> sb.append("<start_of_turn>model\n$content\n<end_of_turn>\n")
            }
            turns++
        }
        if (turns == 0) return null
        sb.append("<start_of_turn>model\n")
        return sb.toString()
    }

    /**
     * Parses an OpenAI `messages` array. Each entry must be an object; `content` may be a string
     * or an array of `{"type":"text","text":…}` parts (other part types are ignored).
     * Returns null when an entry is not an object (the API answers 400).
     */
    fun parseMessages(array: JSONArray): List<Pair<String, String>>? {
        val out = ArrayList<Pair<String, String>>(array.length())
        for (i in 0 until array.length()) {
            val msg = array.opt(i) as? JSONObject ?: return null
            val role = msg.optString("role", "user")
            out.add(role to contentText(msg.opt("content")))
        }
        return out
    }

    private fun contentText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val part = content.opt(i) as? JSONObject ?: continue
                if (part.optString("type", "text") != "text") continue
                val text = part.opt("text") as? String ?: continue
                if (isNotEmpty()) append('\n')
                append(text)
            }
        }
        else -> ""
    }
}
