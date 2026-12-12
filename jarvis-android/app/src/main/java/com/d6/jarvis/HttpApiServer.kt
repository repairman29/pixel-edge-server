package com.d6.jarvis

import android.util.Log
import fi.iki.elonen.NanoHTTPD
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
 *                                   (GET answers 405: a GET is too easy to trigger cross-site.)
 *
 * Every request first passes [ApiGuard]: loopback Host only, no cross-site Origin /
 * Sec-Fetch-Site, JSON bodies only, bodies capped at [ApiGuard.MAX_BODY_BYTES].
 *
 * Errors: 503 + `Retry-After` when the thermal/battery guard refuses local work or the model is
 * busy with an earlier request past the queue deadline; 503 `Model not loaded` (the Rust gateway
 * matches on this text) when no model is loaded; 504 when a generation runs past its deadline
 * (see [LocalInferenceGate]).
 *
 * Binds to loopback by default: every documented client (the Termux gateway, `adb forward`,
 * `ssh -L`) connects via 127.0.0.1.
 */
class HttpApiServer(
    private val port: Int = 9192,
    private val llmEngine: LocalModel,
    host: String = DEFAULT_HOST,
    private val diagnostics: (() -> JSONObject)? = null,
    /** Starts a model load; false when a load is already in progress. */
    private val onLoadModel: (() -> Boolean)? = null,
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

        Log.d(TAG, "$method $path")

        ApiGuard.check(method?.name ?: "", session.headers)?.let {
            Log.w(TAG, "refused $method $path: ${it.message}")
            // The body (if any) is left unread: close so it is not parsed as the next request.
            return error(it.status, it.message).apply { closeConnection(true) }
        }

        return try {
            when {
                method == Method.GET && (path == "/health" || path == "/status") -> handleHealth()
                method == Method.POST && path == "/load-model" -> handleLoadModel()
                path == "/load-model" -> methodNotAllowed("POST")
                method == Method.POST && path == "/infer" -> handleInfer(session)
                method == Method.POST && path == "/v1/chat/completions" -> handleChatCompletions(session)
                path == "/infer" || path == "/v1/chat/completions" -> methodNotAllowed("POST")
                else -> error(404, "not found")
            }
        } catch (e: Exception) {
            // Never let a handler bug take down NanoHTTPD's worker with a bare 500 page.
            Log.e(TAG, "Unhandled error for $method $path", e)
            error(500, "Internal error")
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
    // POST /load-model  (trigger load without Telegram)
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
        val started = onLoadModel.invoke()
        return newFixedLengthResponse(
            Response.Status.ACCEPTED, JSON_TYPE,
            JSONObject().apply {
                put("ok", true)
                put("ready", false)
                put(
                    "message",
                    if (started) "Model load started. Wait 1–2 min then check GET /health or use /v1/chat/completions"
                    else "Model load already in progress. Check GET /health"
                )
            }.toString()
        )
    }

    // ------------------------------------------------------------------
    // POST /infer  { "prompt": "..." }
    // ------------------------------------------------------------------

    private fun handleInfer(session: IHTTPSession): Response {
        val json = when (val body = readJsonBody(session)) {
            is Body.Json -> body.json
            is Body.Rejected -> return body.response
        }
        val prompt = (json.opt("prompt") as? String)?.trim().orEmpty()

        if (prompt.isEmpty()) return badRequest("Missing 'prompt'")
        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")
        refusal()?.let { return it }

        return generate(prompt) { text -> jsonResponse(JSONObject().put("text", text)) }
    }

    // ------------------------------------------------------------------
    // POST /v1/chat/completions  (OpenAI-compatible)
    // ------------------------------------------------------------------

    private fun handleChatCompletions(session: IHTTPSession): Response {
        val json = when (val body = readJsonBody(session)) {
            is Body.Json -> body.json
            is Body.Rejected -> return body.response
        }

        val messagesArray = json.opt("messages") as? JSONArray
            ?: return badRequest("Missing 'messages'")
        if (messagesArray.length() == 0) return badRequest("Empty messages")
        val messages = ChatPrompt.parseMessages(messagesArray)
            ?: return badRequest("Each message must be an object")
        val prompt = ChatPrompt.build(messages)
            ?: return badRequest("No message with a known role (system/user/assistant) and content")

        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")
        refusal()?.let { return it }

        return generate(prompt) { text -> jsonResponse(buildOpenAIResponse(text)) }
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

    private sealed class Body {
        class Json(val json: JSONObject) : Body()
        class Rejected(val response: Response) : Body()
    }

    /** Reads exactly Content-Length bytes (capped by [ApiGuard]) and parses a JSON object. */
    private fun readJsonBody(session: IHTTPSession): Body {
        val length = when (val l = ApiGuard.bodyLength(session.headers)) {
            is ApiGuard.BodyLength.Ok -> l.bytes
            is ApiGuard.BodyLength.Bad -> return Body.Rejected(
                error(l.rejection.status, l.rejection.message).apply { closeConnection(true) }
            )
        }
        val buf = ByteArray(length)
        var read = 0
        try {
            while (read < length) {
                val n = session.inputStream.read(buf, read, length - read)
                if (n == -1) break
                read += n
            }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to read body: ${e.message}")
            return Body.Rejected(badRequest("Could not read body"))
        }
        if (read < length) return Body.Rejected(badRequest("Incomplete body"))
        val json = tryParseJson(String(buf, 0, read, Charsets.UTF_8))
            ?: return Body.Rejected(badRequest("Invalid JSON"))
        return Body.Json(json)
    }

    /**
     * Runs a local generation and maps its failures to HTTP: busy → 503 + Retry-After,
     * deadline → 504, unloaded/shutting down → 503 "Model not loaded", anything else → 500.
     * Error bodies never echo exception messages from the native layer.
     */
    private fun generate(prompt: String, ok: (String) -> Response): Response = try {
        ok(runBlocking { llmEngine.generate(prompt) })
    } catch (e: InferenceBusyException) {
        Log.w(TAG, "Local model busy: ${e.message}")
        withRetryAfter(error(503, "Local model busy with another request"), e.retryAfterMs)
    } catch (e: InferenceTimeoutException) {
        Log.w(TAG, e.message ?: "Local inference timed out")
        error(504, "Local inference timed out after ${e.timeoutMs / 1000}s")
    } catch (e: InferenceClosedException) {
        serviceUnavailable("Model not loaded")
    } catch (e: IllegalStateException) {
        // Unloaded between the isReady check and generate().
        Log.w(TAG, "Model unavailable: ${e.message}")
        serviceUnavailable("Model not loaded")
    } catch (e: Exception) {
        Log.e(TAG, "Inference error", e)
        error(500, "Inference failed")
    }

    private fun tryParseJson(s: String): JSONObject? = try {
        JSONObject(s)
    } catch (e: Exception) {
        null
    }

    private fun jsonResponse(body: JSONObject): Response =
        newFixedLengthResponse(Response.Status.OK, JSON_TYPE, body.toString())

    private fun error(status: Int, msg: String): Response =
        newFixedLengthResponse(statusOf(status), JSON_TYPE, JSONObject().put("error", msg).toString())

    private fun statusOf(code: Int): Response.IStatus =
        Response.Status.lookup(code) ?: object : Response.IStatus {
            override fun getDescription() = "$code"
            override fun getRequestStatus() = code
        }

    private fun badRequest(msg: String): Response = error(400, msg)

    private fun serviceUnavailable(msg: String): Response = error(503, msg)

    private fun methodNotAllowed(allow: String): Response =
        error(405, "method not allowed").apply { addHeader("Allow", allow) }

    private fun withRetryAfter(r: Response, retryAfterMs: Long): Response =
        r.apply { addHeader("Retry-After", PowerGuard.retryAfterSeconds(retryAfterMs).toString()) }

    /** Asks the guard for a local generation slot; returns the 503 to send when refused. */
    private fun refusal(): Response? {
        val admission = admitLocal?.invoke() ?: return null
        return if (admission.allowed) null else guardRefused(admission)
    }

    private fun guardRefused(a: PowerGuard.Admission): Response = withRetryAfter(
        newFixedLengthResponse(
            Response.Status.SERVICE_UNAVAILABLE, JSON_TYPE,
            JSONObject().apply {
                put("error", a.reason ?: "Local inference paused")
                put("retry_after_ms", a.retryAfterMs)
            }.toString()
        ),
        a.retryAfterMs
    )
}
