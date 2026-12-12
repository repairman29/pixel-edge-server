package com.d6.jarvis

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * HTTP server that exposes the LLM via:
 *
 *   POST /infer                     { "prompt": "..." }  → { "text": "..." }
 *   POST /v1/chat/completions       OpenAI-compatible     → OpenAI response shape
 *   GET  /health, /status           → { "ok", "ready", "degraded", "gateway": {…}, … } (see [HealthReport])
 *   POST /load-model                Trigger model load (no Telegram). Returns 202 while loading.
 *
 * When the thermal/battery guard refuses local work, /infer, /v1/chat/completions and
 * /load-model answer 503 with a `Retry-After` header (seconds).
 *
 * Binds to loopback by default: the API is unauthenticated, and every documented
 * client (the Termux gateway, `adb forward`, `ssh -L`) connects via 127.0.0.1.
 */
class HttpApiServer(
    private val port: Int = 9192,
    private val llmEngine: LlmEngine,
    host: String = DEFAULT_HOST,
    private val diagnostics: (() -> JSONObject)? = null,
    private val onLoadModel: (() -> Unit)? = null,
    /** Thermal/battery guard (see [PowerGuard]): asked before each local generation. */
    private val admitLocal: (() -> PowerGuard.Admission)? = null,
    /** True while the guard blocks local inference (no model load, `local_available` false). */
    private val localBlocked: (() -> Boolean)? = null
) : NanoHTTPD(host, port) {

    companion object {
        private const val TAG = "HttpApiServer"
        private val JSON_TYPE = "application/json"
        const val DEFAULT_HOST = "127.0.0.1"
    }

    override fun serve(session: IHTTPSession): Response {
        val rawUri = session.uri
        val path = rawUri.substringBefore('?').trimEnd('/').ifEmpty { "/" }
        val method = session.method

        Log.d(TAG, "$method $path (raw: $rawUri)")

        return when {
            method == Method.GET && (path == "/health" || path == "/status") -> handleHealth()
            (method == Method.POST || method == Method.GET) && path == "/load-model" -> handleLoadModel()
            method == Method.POST && path == "/infer" -> handleInfer(session)
            method == Method.POST && path == "/v1/chat/completions" -> handleChatCompletions(session)
            else -> newFixedLengthResponse(
                Response.Status.NOT_FOUND, JSON_TYPE,
                """{"error":"not found"}"""
            )
        }
    }

    // ------------------------------------------------------------------
    // GET /health
    // ------------------------------------------------------------------

    private fun handleHealth(): Response {
        val extra = try {
            diagnostics?.invoke()
        } catch (e: Exception) {
            Log.w(TAG, "diagnostics failed: ${e.message}")
            null
        }
        val blocked = try {
            localBlocked?.invoke() ?: false
        } catch (e: Exception) {
            false
        }
        return jsonResponse(HealthReport.build(llmEngine.isReady, llmEngine.loadError, extra, blocked))
    }

    // ------------------------------------------------------------------
    // POST or GET /load-model  (trigger load without Telegram)
    // ------------------------------------------------------------------

    private fun handleLoadModel(): Response {
        if (llmEngine.isReady) {
            return newFixedLengthResponse(
                Response.Status.OK, JSON_TYPE,
                JSONObject().apply {
                    put("ok", true)
                    put("ready", true)
                    put("message", "Model already loaded")
                }.toString()
            )
        }
        if (localBlocked?.invoke() == true) {
            return guardRefused(PowerGuard.Admission(false, 60_000L, "Model load paused by the thermal/battery guard"))
        }
        if (onLoadModel == null) {
            return newFixedLengthResponse(
                Response.Status.NOT_IMPLEMENTED, JSON_TYPE,
                JSONObject().put("error", "Load not available").toString()
            )
        }
        onLoadModel.invoke()
        return newFixedLengthResponse(
            Response.Status.ACCEPTED, JSON_TYPE,
            JSONObject().apply {
                put("ok", true)
                put("ready", false)
                put("message", "Model load started. Wait 1–2 min then check GET /health or use /v1/chat/completions")
            }.toString()
        )
    }

    // ------------------------------------------------------------------
    // POST /infer  { "prompt": "..." }
    // ------------------------------------------------------------------

    private fun handleInfer(session: IHTTPSession): Response {
        val body = readBody(session) ?: return badRequest("Could not read body")
        val json = tryParseJson(body) ?: return badRequest("Invalid JSON")
        val prompt = json.optString("prompt", "").trim()

        if (prompt.isEmpty()) return badRequest("Missing 'prompt'")
        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")
        refusal()?.let { return it }

        return try {
            val text = runBlocking { llmEngine.generate(prompt) }
            jsonResponse(JSONObject().put("text", text))
        } catch (e: Exception) {
            Log.e(TAG, "Inference error", e)
            errorResponse("Inference failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // POST /v1/chat/completions  (OpenAI-compatible)
    // ------------------------------------------------------------------

    private fun handleChatCompletions(session: IHTTPSession): Response {
        val body = readBody(session) ?: return badRequest("Could not read body")
        val json = tryParseJson(body) ?: return badRequest("Invalid JSON")

        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")

        // Parse messages array
        val messagesArray = json.optJSONArray("messages")
            ?: return badRequest("Missing 'messages'")

        val messages = mutableListOf<Pair<String, String>>()
        for (i in 0 until messagesArray.length()) {
            val msg = messagesArray.getJSONObject(i)
            val role = msg.optString("role", "user")
            val content = msg.optString("content", "")
            messages.add(Pair(role, content))
        }

        if (messages.isEmpty()) return badRequest("Empty messages")

        val prompt = llmEngine.buildChatPrompt(messages)
        refusal()?.let { return it }

        return try {
            val text = runBlocking { llmEngine.generate(prompt) }
            val responseBody = buildOpenAIResponse(text)
            jsonResponse(responseBody)
        } catch (e: Exception) {
            Log.e(TAG, "Chat completion error", e)
            errorResponse("Inference failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun buildOpenAIResponse(text: String): JSONObject {
        val message = JSONObject().apply {
            put("role", "assistant")
            put("content", text)
        }
        val choice = JSONObject().apply {
            put("index", 0)
            put("message", message)
            put("finish_reason", "stop")
        }
        return JSONObject().apply {
            put("id", "chatcmpl-jarvis-${System.currentTimeMillis()}")
            put("object", "chat.completion")
            put("created", System.currentTimeMillis() / 1000)
            put("model", "jarvis-npu")
            put("choices", JSONArray().put(choice))
            put("usage", JSONObject().apply {
                put("prompt_tokens", 0)
                put("completion_tokens", 0)
                put("total_tokens", 0)
            })
        }
    }

    private fun readBody(session: IHTTPSession): String? {
        return try {
            val contentLength = session.headers["content-length"]?.toIntOrNull() ?: return null
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = session.inputStream.read(buf, read, contentLength - read)
                if (n == -1) break
                read += n
            }
            String(buf, 0, read)
        } catch (e: IOException) {
            Log.e(TAG, "Failed to read body", e)
            null
        }
    }

    private fun tryParseJson(s: String): JSONObject? = try {
        JSONObject(s)
    } catch (e: Exception) {
        null
    }

    private fun jsonResponse(body: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, JSON_TYPE, body.toString())

    private fun badRequest(msg: String): Response =
        newFixedLengthResponse(
            Response.Status.BAD_REQUEST, JSON_TYPE,
            JSONObject().put("error", msg).toString()
        )

    private fun serviceUnavailable(msg: String): Response =
        newFixedLengthResponse(
            Response.Status.SERVICE_UNAVAILABLE, JSON_TYPE,
            JSONObject().put("error", msg).toString()
        )

    /** Asks the guard for a local generation slot; returns the 503 to send when refused. */
    private fun refusal(): Response? {
        val admission = admitLocal?.invoke() ?: return null
        return if (admission.allowed) null else guardRefused(admission)
    }

    private fun guardRefused(a: PowerGuard.Admission): Response =
        newFixedLengthResponse(
            Response.Status.SERVICE_UNAVAILABLE, JSON_TYPE,
            JSONObject().apply {
                put("error", a.reason ?: "Local inference paused")
                put("retry_after_ms", a.retryAfterMs)
            }.toString()
        ).apply { addHeader("Retry-After", PowerGuard.retryAfterSeconds(a.retryAfterMs).toString()) }

    private fun errorResponse(msg: String): Response =
        newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR, JSON_TYPE,
            JSONObject().put("error", msg).toString()
        )
}
