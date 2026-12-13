package com.d6.jarvis

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.Socket

/**
 * HTTP server that exposes the LLM via:
 *
 *   POST /infer                     { "prompt": "..." }  → { "text": "..." }
 *   POST /v1/chat/completions       OpenAI-compatible     → OpenAI response shape
 *   GET  /health, /status           → { "ok", "ready", "degraded", "gateway": {…}, … } (see [HealthReport])
 *   POST /load-model                Trigger model load (no Telegram). Returns 202 while loading.
 *
 * When the thermal/battery guard refuses local work, /infer, /v1/chat/completions and
 * /load-model answer 503 with a `Retry-After` header (seconds). When the model is busy with
 * another reply for longer than [LlmEngine.QUEUE_TIMEOUT_MS]: 503 + `Retry-After`; when a reply
 * takes longer than [LlmEngine.GENERATION_TIMEOUT_MS]: 504.
 *
 * Every request first passes [RequestGuard] (loopback Host, no cross-site / cross-origin
 * browser requests, JSON bodies only, 1 MiB body cap).
 *
 * Binds to loopback by default: the API is unauthenticated, and every documented
 * client (the Termux gateway, `adb forward`, `ssh -L`) connects via 127.0.0.1.
 */
class HttpApiServer(
    private val port: Int = 9192,
    private val llmEngine: LocalModel,
    host: String = DEFAULT_HOST,
    private val diagnostics: (() -> JSONObject)? = null,
    private val onLoadModel: (() -> Unit)? = null,
    /** Thermal/battery guard (see [PowerGuard]): asked before each local generation. */
    private val admitLocal: (() -> PowerGuard.Admission)? = null,
    /** True while the guard blocks local inference (no model load, `local_available` false). */
    private val localBlocked: (() -> Boolean)? = null,
    /** Gives an admission back when its generation never ran (busy, not loaded, failed early). */
    private val refundLocal: ((PowerGuard.Admission) -> Unit)? = null,
    maxConnections: Int = BoundedAsyncRunner.DEFAULT_MAX_CONNECTIONS
) : NanoHTTPD(host, port) {

    /** Caps concurrent connections; NanoHTTPD's default starts an unbounded thread per connection. */
    val connections = BoundedAsyncRunner(maxConnections).also { setAsyncRunner(it) }

    /** The client socket of the request this thread is serving (NanoHTTPD's session hides it). */
    private val currentClient = ThreadLocal<ClientWatch?>()

    /** Remembers each connection's socket on its request thread, so a request can notice its
     *  client hanging up while it waits on the model (see [generateOr]). */
    private inner class WatchedClientHandler(input: InputStream, private val socket: Socket) :
        ClientHandler(input, socket) {
        override fun run() {
            currentClient.set(ClientWatch(socket))
            try {
                super.run()
            } finally {
                currentClient.remove()
            }
        }
    }

    override fun createClientHandler(finalAccept: Socket, inputStream: InputStream): ClientHandler =
        WatchedClientHandler(inputStream, finalAccept)

    companion object {
        private const val TAG = "HttpApiServer"
        private val JSON_TYPE = "application/json"
        const val DEFAULT_HOST = "127.0.0.1"
        /** How often a request waiting on the model checks that its client is still there. */
        const val CLIENT_POLL_MS = 100L
        /** nginx's "client closed request"; only ever written to a socket that is already gone. */
        private const val CLIENT_CLOSED = 499

        /** NanoHTTPD's Status enum has no 504. */
        private val GATEWAY_TIMEOUT = object : Response.IStatus {
            override fun getDescription() = "504 Gateway Timeout"
            override fun getRequestStatus() = 504
        }

        private fun statusOf(code: Int): Response.IStatus =
            Response.Status.lookup(code) ?: object : Response.IStatus {
                override fun getDescription() = "$code Error"
                override fun getRequestStatus() = code
            }
    }

    override fun serve(session: IHTTPSession): Response {
        val rawUri = session.uri
        val path = rawUri.substringBefore('?').trimEnd('/').ifEmpty { "/" }
        val method = session.method

        Log.d(TAG, "$method $path (raw: $rawUri)")

        val readsBody = method == Method.POST && (path == "/infer" || path == "/v1/chat/completions")
        RequestGuard.check(method.name, session.headers, readsBody)?.let { rejection ->
            Log.w(TAG, "refused $method $path: ${rejection.message}")
            // The body was never read; on a keep-alive connection it would be parsed as the next
            // request (a stray 400 for the client's next call). Close the connection instead.
            return newFixedLengthResponse(
                statusOf(rejection.status), JSON_TYPE,
                JSONObject().put("error", rejection.message).toString()
            ).apply { closeConnection(true) }
        }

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
        if (llmEngine.isLoading) {
            return newFixedLengthResponse(
                Response.Status.ACCEPTED, JSON_TYPE,
                JSONObject().apply {
                    put("ok", true)
                    put("ready", false)
                    put("loading", true)
                    put("message", "Model load already in progress")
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
        val prompt = try {
            ChatRequest.prompt(ChatRequest.parseObject(body))
        } catch (e: ChatRequest.Invalid) {
            return invalid(e)
        }
        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")
        val admission = admit()
        if (admission != null && !admission.allowed) return guardRefused(admission)

        return generateOr(prompt, admission) { text -> jsonResponse(JSONObject().put("text", text)) }
    }

    // ------------------------------------------------------------------
    // POST /v1/chat/completions  (OpenAI-compatible)
    // ------------------------------------------------------------------

    private fun handleChatCompletions(session: IHTTPSession): Response {
        val body = readBody(session) ?: return badRequest("Could not read body")
        val json = try {
            ChatRequest.parseObject(body)
        } catch (e: ChatRequest.Invalid) {
            return invalid(e)
        }

        if (!llmEngine.isReady) return serviceUnavailable("Model not loaded")

        // Every entry is checked: a non-object entry used to throw out of serve(), and NanoHTTPD
        // then dropped the connection without any response.
        val messages = try {
            ChatRequest.messages(json)
        } catch (e: ChatRequest.Invalid) {
            return invalid(e)
        }

        val prompt = llmEngine.buildChatPrompt(messages)
        val admission = admit()
        if (admission != null && !admission.allowed) return guardRefused(admission)

        return generateOr(prompt, admission) { text -> jsonResponse(buildOpenAIResponse(text)) }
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

    /**
     * Runs one local generation and maps busy / timeout / failure to HTTP. When the generation
     * never ran (busy, not loaded, failed), the guard admission is refunded. A timeout is not
     * refunded: the generation did run and keeps running.
     */
    private fun generateOr(prompt: String, admission: PowerGuard.Admission?, ok: (String) -> Response): Response {
        val watch = currentClient.get()
        return try {
            ok(runBlocking { generateWhileConnected(prompt, watch) })
        } catch (e: ClientGoneException) {
            // Nobody to answer. A queued turn was given up (no generation for a client that
            // left); a generation already running finishes inside the model slot, which keeps
            // the model until it ends. This thread and its connection slot are free now.
            Log.w(TAG, "client hung up while waiting for the model")
            newFixedLengthResponse(statusOf(CLIENT_CLOSED), JSON_TYPE, """{"error":"client disconnected"}""")
                .apply { closeConnection(true) }
        } catch (e: Exception) {
            mapFailure(e, admission)
        }.apply { if (watch?.consumedInput == true) closeConnection(true) }
    }

    /**
     * [LocalModel.generate], cancelled as soon as the client hangs up. Without this a client that
     * left kept its request thread (one of the [BoundedAsyncRunner] slots) for the whole queue
     * wait plus generation, and a request still queued went on to run a full generation for
     * nobody. That happened routinely: server.py gives up on Jarvis after REFLEXIVE_TIMEOUT
     * (15 s) while a request may queue here for 30 s.
     */
    private suspend fun generateWhileConnected(prompt: String, watch: ClientWatch?): String = coroutineScope {
        val generation = async { llmEngine.generate(prompt) }
        if (watch != null) {
            val watcher = launch {
                while (true) {
                    delay(CLIENT_POLL_MS)
                    if (watch.isGone()) {
                        generation.cancel(ClientGoneException())
                        break
                    }
                }
            }
            generation.invokeOnCompletion { watcher.cancel() }
        }
        try {
            generation.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (watch?.gone == true) throw ClientGoneException()
            throw e
        }
    }

    private fun mapFailure(e: Exception, admission: PowerGuard.Admission?): Response = when (e) {
        is ModelBusyException -> {
        refund(admission)
        Log.w(TAG, "Model busy: ${e.message}")
        serviceUnavailable(e.message ?: "Model busy").apply {
            addHeader("Retry-After", PowerGuard.retryAfterSeconds(e.retryAfterMs).toString())
        }
    }
        is ModelTimeoutException -> {
            Log.w(TAG, "Generation timed out: ${e.message}")
            newFixedLengthResponse(GATEWAY_TIMEOUT, JSON_TYPE, JSONObject().put("error", e.message).toString())
        }
        is ModelNotLoadedException -> {
            refund(admission)
            serviceUnavailable("Model not loaded")
        }
        else -> {
            refund(admission)
            Log.e(TAG, "Inference error", e)
            errorResponse("Inference failed: ${e.message}")
        }
    }

    private fun refund(admission: PowerGuard.Admission?) {
        if (admission != null && admission.allowed) {
            try {
                refundLocal?.invoke(admission)
            } catch (e: Exception) {
                Log.w(TAG, "refund failed: ${e.message}")
            }
        }
    }

    private fun invalid(e: ChatRequest.Invalid): Response =
        newFixedLengthResponse(statusOf(e.status), JSON_TYPE, JSONObject().put("error", e.message).toString())

    private fun readBody(session: IHTTPSession): String? {
        return try {
            val contentLength = session.headers["content-length"]?.toIntOrNull() ?: return null
            // RequestGuard already refused anything larger; never allocate an attacker's size.
            if (contentLength < 0 || contentLength > RequestGuard.MAX_BODY_BYTES) return null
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

    /** Asks the guard for a local generation slot (null when no guard is wired). */
    private fun admit(): PowerGuard.Admission? = admitLocal?.invoke()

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
