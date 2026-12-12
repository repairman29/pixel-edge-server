package com.d6.jarvis

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Runs a tool the gateway asked for. [ToolExecutor] is the on-device implementation. */
fun interface ToolRunner {
    suspend fun execute(toolName: String, args: JSONObject): String
}

/**
 * Thrown when the gateway cannot be reached (connection refused, timeout,
 * 5xx from a proxy in front of it). Callers should fall back to the local LLM;
 * [GatewayClient.isAvailable] is already false when this is thrown.
 */
class GatewayUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * HTTP client for the gateway running in Termux: by default the pixel-agent-v2 Python gateway
 * on 127.0.0.1:18790 (OpenClaw / clawdbot and the Rust gateway use 18789; see GatewayConfig).
 * Sends `Authorization: Bearer <apiKey>` on every request when a usable token is configured.
 * Handles chat completions and tool execution.
 */
class GatewayClient(
    private val baseUrl: String = GatewayConfig.DEFAULT_URL,
    private val toolRunner: ToolRunner,
    private val apiKey: String? = null,
    private val client: OkHttpClient = defaultHttpClient(),
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        private const val TAG = "GatewayClient"
        private const val TIMEOUT_SECONDS = 60L
        private const val HEALTH_TIMEOUT_SECONDS = 5L
        private const val MAX_TOKENS = 8192
        private const val TEMPERATURE = 0.7

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    // Health probes must fail fast: a stalled gateway shouldn't block the monitor for a minute.
    private val healthClient: OkHttpClient = client.newBuilder()
        .connectTimeout(HEALTH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(HEALTH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(HEALTH_TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)
        .build()

    @Volatile
    var isAvailable = false
        private set

    // Diagnostics (surfaced via /health, /status and Telegram /gateway)
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastOkAtMs: Long? = null
        private set
    @Volatile var lastCheckAtMs: Long? = null
        private set
    @Volatile var consecutiveFailures: Int = 0
        private set
    @Volatile var lastLatencyMs: Long? = null
        private set

    val url: String get() = baseUrl

    private fun recordSuccess(latencyMs: Long) {
        val now = clock()
        isAvailable = true
        lastCheckAtMs = now
        lastOkAtMs = now
        lastLatencyMs = latencyMs
        consecutiveFailures = 0
        lastError = null
    }

    private fun recordFailure(error: String) {
        isAvailable = false
        lastCheckAtMs = clock()
        consecutiveFailures++
        lastError = error
    }

    // Validated once: a token with spaces/control characters would make OkHttp throw.
    private val authHeader: String? = GatewayConfig.authorizationHeader(apiKey)

    /** True when a token was supplied but cannot be sent as a header (e.g. contains a newline). */
    val tokenRejected: Boolean = !apiKey.isNullOrEmpty() && authHeader == null

    val hasToken: Boolean get() = authHeader != null

    private fun Request.Builder.withAuth(): Request.Builder = apply {
        authHeader?.let { header("Authorization", it) }
    }

    /** Structured snapshot for health endpoints. Never includes the API key. */
    fun diagnostics(): JSONObject = JSONObject().apply {
        put("url", baseUrl)
        put("available", isAvailable)
        put("auth_configured", !apiKey.isNullOrEmpty())
        put("consecutive_failures", consecutiveFailures)
        put("last_ok_at_ms", lastOkAtMs ?: JSONObject.NULL)
        put("last_check_at_ms", lastCheckAtMs ?: JSONObject.NULL)
        put("last_latency_ms", lastLatencyMs ?: JSONObject.NULL)
        put("last_error", lastError ?: JSONObject.NULL)
    }

    /**
     * Check if gateway is available
     */
    suspend fun checkHealth(): Boolean = withContext(Dispatchers.IO) {
        val started = clock()
        try {
            val request = Request.Builder()
                .url("$baseUrl/health")
                .get()
                .withAuth()
                .build()

            healthClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    recordSuccess(clock() - started)
                } else {
                    recordFailure("health HTTP ${response.code}")
                }
                Log.d(TAG, "Gateway health check: $isAvailable (${response.code})")
                isAvailable
            }
        } catch (e: Exception) {
            recordFailure("health: ${e.javaClass.simpleName}: ${e.message}")
            Log.w(TAG, "Gateway unavailable: ${e.message}")
            false
        }
    }

    /**
     * Send message to gateway and get response.
     * Runs the tool-call loop and returns the final text response.
     *
     * @throws GatewayUnavailableException when the gateway can't be reached, so the
     *         caller can fall back to the local LLM instead of showing an error string.
     */
    suspend fun chat(
        messages: List<Map<String, String>>,
        tools: List<Map<String, Any>>? = null,
        maxIterations: Int = 5
    ): String = withContext(Dispatchers.IO) {
        val conversation = messages.map { msg ->
            GatewayProtocol.message(msg["role"] ?: "user", msg["content"] ?: "")
        }.toMutableList()

        repeat(maxIterations) { i ->
            Log.d(TAG, "Chat iteration ${i + 1}")

            when (val turn = GatewayProtocol.parseResponse(sendChatRequest(conversation, tools))) {
                is GatewayProtocol.Turn.Error -> return@withContext "[ERROR: ${turn.message}]"
                is GatewayProtocol.Turn.Final -> return@withContext turn.text
                is GatewayProtocol.Turn.ToolCalls -> {
                    // The assistant message must keep its tool_calls, and each tool
                    // result must carry tool_call_id, or the next request is rejected.
                    conversation.add(turn.assistantMessage)
                    for (call in turn.calls) {
                        conversation.add(GatewayProtocol.toolResultMessage(call.id, executeToolCall(call)))
                    }
                }
            }
        }

        "[ERROR: Max iterations reached without completion]"
    }

    /**
     * Send single chat request to gateway.
     * Transport failures and 502/503/504 throw [GatewayUnavailableException];
     * other HTTP errors come back as an `error` object.
     */
    private fun sendChatRequest(
        messages: List<JSONObject>,
        tools: List<Map<String, Any>>?
    ): JSONObject {
        val jsonBody = GatewayProtocol.buildRequest(messages, tools, MAX_TOKENS, TEMPERATURE)
        val request = Request.Builder()
            .url("$baseUrl/v1/chat/completions")
            .post(jsonBody.toString().toRequestBody("application/json".toMediaType()))
            .withAuth()
            .build()

        val started = clock()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                return when {
                    response.isSuccessful -> {
                        recordSuccess(clock() - started)
                        try {
                            JSONObject(body.ifBlank { "{}" })
                        } catch (e: JSONException) {
                            JSONObject().put("error", "Gateway returned invalid JSON")
                        }
                    }
                    response.code in 502..504 -> {
                        recordFailure("chat HTTP ${response.code}")
                        throw GatewayUnavailableException("Gateway HTTP ${response.code}")
                    }
                    response.code == 401 || response.code == 403 -> {
                        // Gateway is up; our credentials are wrong. Don't flip availability.
                        lastError = "chat HTTP ${response.code} (check GATEWAY TOKEN in the app)"
                        JSONObject().put("error", GatewayConfig.describeHttpError(response.code, response.message))
                    }
                    else -> JSONObject().put("error", "HTTP ${response.code}: ${response.message}")
                }
            }
        } catch (e: GatewayUnavailableException) {
            throw e
        } catch (e: IOException) {
            recordFailure("chat: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Request failed: ${e.message}")
            throw GatewayUnavailableException("Gateway unreachable: ${e.message}", e)
        }
    }

    /**
     * Execute a tool call from the gateway
     */
    private suspend fun executeToolCall(call: GatewayProtocol.ToolCall): String {
        Log.d(TAG, "Executing tool: ${call.name}")
        return try {
            toolRunner.execute(call.name, JSONObject(call.arguments))
        } catch (e: JSONException) {
            "Error executing tool ${call.name}: arguments are not valid JSON"
        } catch (e: Exception) {
            Log.e(TAG, "Tool execution failed: ${call.name}", e)
            "Error executing tool ${call.name}: ${e.message}"
        }
    }

    /**
     * Get available tools.
     * Clawdbot gateway does not expose a /v1/tools endpoint — it handles tool
     * dispatch internally. We expose the set of tools the Android side can
     * execute so the gateway can surface them in the tool-call loop.
     */
    fun getTools(): List<Map<String, Any>> = getDefaultTools()

    /**
     * Default tools when gateway doesn't provide them
     */
    private fun getDefaultTools(): List<Map<String, Any>> {
        return listOf(
            mapOf(
                "type" to "function",
                "function" to mapOf(
                    "name" to "shell",
                    "description" to "Execute shell command",
                    "parameters" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "command" to mapOf("type" to "string")
                        ),
                        "required" to listOf("command")
                    )
                )
            ),
            mapOf(
                "type" to "function",
                "function" to mapOf(
                    "name" to "read_file",
                    "description" to "Read file contents",
                    "parameters" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "path" to mapOf("type" to "string"),
                            "limit" to mapOf("type" to "integer")
                        ),
                        "required" to listOf("path")
                    )
                )
            ),
            mapOf(
                "type" to "function",
                "function" to mapOf(
                    "name" to "write_file",
                    "description" to "Write content to file",
                    "parameters" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "path" to mapOf("type" to "string"),
                            "content" to mapOf("type" to "string")
                        ),
                        "required" to listOf("path", "content")
                    )
                )
            ),
            mapOf(
                "type" to "function",
                "function" to mapOf(
                    "name" to "list_directory",
                    "description" to "List directory contents",
                    "parameters" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "path" to mapOf("type" to "string")
                        ),
                        "required" to listOf("path")
                    )
                )
            )
        )
    }

    fun shutdown() {
        client.dispatcher.executorService.shutdown()
    }
}
