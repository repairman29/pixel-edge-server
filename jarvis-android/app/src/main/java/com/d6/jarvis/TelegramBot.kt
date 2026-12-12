package com.d6.jarvis

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Telegram bot using long polling.
 *
 * When a message arrives, [onMessage] is called with (chatId, senderUserId, text).
 * Whatever string it returns is sent back to the user. Senders for which
 * [isAllowedSender] returns false are ignored silently (no typing, no reply).
 *
 * The bot token is part of every Telegram API URL, so URLs are never logged.
 *
 * Usage:
 *   val bot = TelegramBot(token) { chatId, userId, text -> llm.generate(text) }
 *   bot.start(serviceCoroutineScope)
 */
class TelegramBot(
    private val token: String,
    private val isAllowedSender: (userId: Long?) -> Boolean = { true },
    private val onMessage: suspend (chatId: Long, userId: Long?, text: String) -> String
) {

    companion object {
        private const val TAG = "TelegramBot"
        private const val POLL_TIMEOUT_SEC = 30
        private const val CONFLICT_BACKOFF_MS = 45_000L  // 45 seconds for 409 errors
    }

    /** Another client is long-polling the same token (HTTP 409). */
    class ConflictException(message: String) : Exception(message)

    // Contains the bot token: never log this.
    private val baseUrl = "https://api.telegram.org/bot$token"

    // Separate client with long read timeout for polling
    private val pollClient = OkHttpClient.Builder()
        .readTimeout((POLL_TIMEOUT_SEC + 5).toLong(), TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    // Fast client for sending messages
    private val sendClient = OkHttpClient.Builder()
        .readTimeout(10, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    var isRunning = false
        private set

    // Polling errors back off 2 s -> 60 s (jittered) instead of retrying every 5 s forever;
    // a network change (see onNetworkChanged) ends the wait at once.
    private val loop = ReconnectLoop(
        backoff = Backoff(initialMs = 2_000L, maxMs = 60_000L),
        conflictDelayMs = CONFLICT_BACKOFF_MS,
        isConflict = { it is ConflictException },
        onFailure = { e, delayMs ->
            if (e is ConflictException) Log.w(TAG, "${e.message}; backing off ${delayMs / 1000}s")
            else Log.e(TAG, "Polling error: ${e.message}; retrying in ${delayMs}ms")
        }
    )

    val lastError: String? get() = loop.lastError

    private var pollingJob: Job? = null
    private var offset = 0L

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    fun start(scope: CoroutineScope) {
        if (isRunning) return
        isRunning = true
        Log.d(TAG, "Starting Telegram bot polling")

        pollingJob = scope.launch(Dispatchers.IO) {
            loop.run(keepGoing = { isRunning }) {
                // 409 usually means the OpenClaw gateway or pixel-agent polls the same token.
                val updates = fetchUpdates()
                for (update in updates) {
                    processUpdate(update, scope)
                }
            }
        }
    }

    /**
     * The device's network came back or switched path (Wi-Fi <-> cellular, VPN up/down).
     * Abandon a long poll that may be stuck on a dead socket and retry now.
     */
    fun onNetworkChanged() {
        if (!isRunning) return
        pollClient.dispatcher.cancelAll()
        loop.wake()
    }

    /** Polling state for /health (no token, no URLs). */
    fun diagnostics(): JSONObject = loop.diagnostics().apply { put("running", isRunning) }

    fun stop() {
        isRunning = false
        pollingJob?.cancel()
        pollingJob = null
        Log.d(TAG, "Telegram bot stopped")
    }

    // ------------------------------------------------------------------
    // Polling
    // ------------------------------------------------------------------

    private fun fetchUpdates(): List<JSONObject> {
        val url = "$baseUrl/getUpdates?offset=$offset&timeout=$POLL_TIMEOUT_SEC&allowed_updates=[\"message\"]"
        val request = Request.Builder().url(url).build()

        val (code, body) = pollClient.newCall(request).execute().use { response ->
            response.code to response.body?.string()
        }

        if (code == 409) {
            throw ConflictException("getUpdates conflict (409): another client is polling this bot token")
        }
        if (code !in 200..299 || body == null) {
            throw Exception("getUpdates failed: $code")
        }

        val json = JSONObject(body)
        if (!json.getBoolean("ok")) {
            throw Exception("Telegram error: ${json.optString("description")}")
        }

        val result = json.getJSONArray("result")
        return (0 until result.length()).map { result.getJSONObject(it) }
    }

    private fun processUpdate(update: JSONObject, scope: CoroutineScope) {
        val updateId = update.getLong("update_id")
        offset = updateId + 1  // Advance so we don't reprocess

        val message = update.optJSONObject("message") ?: return
        val chatId = message.getJSONObject("chat").getLong("id")
        val text = message.optString("text", "").trim()
        val from = message.optJSONObject("from")
        val userId = from?.optLong("id")?.takeIf { from.has("id") }

        if (text.isEmpty()) return

        if (!isAllowedSender(userId)) {
            Log.w(TAG, "Ignoring message from non-allowlisted user=$userId chat=$chatId")
            return
        }

        Log.d(TAG, "Message from user=$userId chat=$chatId (${text.length} chars)")

        scope.launch(Dispatchers.IO) {
            // Send typing indicator
            sendChatAction(chatId, "typing")

            val reply = try {
                onMessage(chatId, userId, text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "onMessage error", e)
                "Sorry, I hit an error: ${e.message}"
            }

            Log.d(TAG, "Sending reply to $chatId (${reply.length} chars)")
            sendMessage(chatId, reply)
        }
    }

    // ------------------------------------------------------------------
    // Sending
    // ------------------------------------------------------------------

    fun sendMessage(chatId: Long, text: String) {
        val truncated = if (text.length > 4096) text.take(4096) else text

        val body = JSONObject().apply {
            put("chat_id", chatId)
            put("text", truncated)
            put("parse_mode", "Markdown")
        }.toString().toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url("$baseUrl/sendMessage")
            .post(body)
            .build()

        try {
            sendClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string() ?: "No error body"
                    Log.e(TAG, "sendMessage failed: HTTP ${response.code} - $errorBody")
                    
                    // Retry without markdown if parse error
                    val plainBody = JSONObject().apply {
                        put("chat_id", chatId)
                        put("text", truncated)
                    }.toString().toRequestBody("application/json".toMediaType())

                    val retryRequest = Request.Builder()
                        .url("$baseUrl/sendMessage")
                        .post(plainBody)
                        .build()
                    sendClient.newCall(retryRequest).execute().close()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendMessage failed", e)
        }
    }

    private fun sendChatAction(chatId: Long, action: String) {
        val body = JSONObject().apply {
            put("chat_id", chatId)
            put("action", action)
        }.toString().toRequestBody("application/json".toMediaType())

        val request = Request.Builder()
            .url("$baseUrl/sendChatAction")
            .post(body)
            .build()

        try {
            sendClient.newCall(request).execute().close()
        } catch (e: Exception) {
            // Non-critical, ignore
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    fun getBotInfo(): String? {
        return try {
            val request = Request.Builder().url("$baseUrl/getMe").build()
            val body = sendClient.newCall(request).execute().use { it.body?.string() } ?: return null
            val json = JSONObject(body)
            if (json.getBoolean("ok")) {
                val result = json.getJSONObject("result")
                "@${result.getString("username")}"
            } else null
        } catch (e: Exception) {
            null
        }
    }
}
