package com.d6.jarvis

/**
 * The on-device model as [HttpApiServer] and the service use it. [LlmEngine] (MediaPipe) is the
 * real one; the JVM contract tests plug in a fake so the real HTTP server can run without an
 * Android device or a model file.
 */
interface LocalModel {
    val isReady: Boolean
    val isLoading: Boolean
    val loadError: String?

    /**
     * @throws ModelNotLoadedException, ModelBusyException, ModelTimeoutException (see [ModelSlot])
     */
    suspend fun generate(prompt: String): String

    fun buildChatPrompt(messages: List<Pair<String, String>>): String = ChatPrompt.gemma(messages)
}

object ChatPrompt {
    /** Gemma instruct turn format for a list of (role, content). */
    fun gemma(messages: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        for ((role, content) in messages) {
            when (role) {
                "system" -> sb.append("<start_of_turn>user\n[System: $content]\n<end_of_turn>\n")
                "user" -> sb.append("<start_of_turn>user\n$content\n<end_of_turn>\n")
                "assistant" -> sb.append("<start_of_turn>model\n$content\n<end_of_turn>\n")
            }
        }
        sb.append("<start_of_turn>model\n")
        return sb.toString()
    }
}
