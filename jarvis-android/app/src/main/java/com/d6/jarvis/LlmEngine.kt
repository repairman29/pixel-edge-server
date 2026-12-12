package com.d6.jarvis

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Wraps MediaPipe LlmInference with dual backend support (CPU & GPU/NPU).
 * Auto-detects and uses GPU/NPU when available, falls back to CPU.
 *
 * The native model lives in a [ModelSlot]: one generation at a time, bounded queue wait and
 * generation timeout, one load at a time, and never closed while a generation is running on it.
 */
class LlmEngine(private val context: Context) {

    companion object {
        private const val TAG = "LlmEngine"
        const val DEFAULT_MODEL_PATH = "/data/local/tmp/llm/model.task"
        const val MAX_TOKENS = 512
        /** How long a request waits for the model to finish someone else's reply. */
        const val QUEUE_TIMEOUT_MS = 30_000L
        /** How long a request waits for its own reply (CPU generation of 512 tokens can be slow). */
        const val GENERATION_TIMEOUT_MS = 120_000L

        enum class BackendPreference {
            AUTO,      // Try GPU first, fallback to CPU
            CPU,       // Force CPU only
            GPU        // Force GPU/NPU only
        }
    }

    private val slot = ModelSlot<LlmInference>(
        closeModel = { it.close() },
        queueTimeoutMs = QUEUE_TIMEOUT_MS,
        generationTimeoutMs = GENERATION_TIMEOUT_MS
    )

    val isReady: Boolean get() = slot.isLoaded

    /** A load is in progress; a second one would be refused. */
    val isLoading: Boolean get() = slot.isLoading

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    var activeBackend: LlmInference.Backend? = null
        private set

    /**
     * Load the model with automatic backend detection.
     * Uses GPU/NPU if available, otherwise falls back to CPU.
     *
     * @return false when a load is already running (nothing new was started), true otherwise.
     * @throws Exception when every backend failed ([loadError] says why).
     */
    suspend fun initialize(
        modelPath: String = DEFAULT_MODEL_PATH,
        preference: BackendPreference = BackendPreference.AUTO
    ): Boolean = withContext(Dispatchers.IO) {
        Log.d(TAG, "Loading model from $modelPath with preference: $preference")
        var backend: LlmInference.Backend? = null
        val result = try {
            slot.load {
                val backends = when (preference) {
                    BackendPreference.CPU -> listOf(LlmInference.Backend.CPU)
                    BackendPreference.GPU -> listOf(LlmInference.Backend.GPU)
                    BackendPreference.AUTO -> listOf(LlmInference.Backend.GPU, LlmInference.Backend.CPU)
                }
                var last: Exception? = null
                for (b in backends) {
                    try {
                        val created = create(modelPath, b)
                        backend = b
                        return@load created
                    } catch (e: Exception) {
                        Log.w(TAG, "${b.name} initialization failed: ${e.message}")
                        last = e
                    }
                }
                throw last ?: IllegalStateException("no backend")
            }
        } catch (e: Exception) {
            loadError = "Failed to initialize (${preference.name}): ${e.message}"
            Log.e(TAG, loadError!!, e)
            throw e
        }
        when (result) {
            ModelSlot.LoadResult.ALREADY_LOADING -> {
                Log.d(TAG, "Model load already in progress; not starting another")
                false
            }
            ModelSlot.LoadResult.DISCARDED -> {
                Log.d(TAG, "Engine shut down while loading; discarded the new model")
                true
            }
            ModelSlot.LoadResult.LOADED -> {
                loadError = null // a failed GPU attempt must not linger once CPU works
                activeBackend = backend
                Log.d(TAG, "Model loaded with ${backend?.name} backend")
                true
            }
        }
    }

    private fun create(modelPath: String, backend: LlmInference.Backend): LlmInference {
        Log.d(TAG, "Configuring for ${if (backend == LlmInference.Backend.GPU) "GPU/NPU" else "CPU"} execution")
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelPath)
            .setMaxTokens(MAX_TOKENS)
            .setPreferredBackend(backend)
            .build()
        return LlmInference.createFromOptions(context, options)
    }

    /**
     * Generate a response for [prompt]. Serialized: concurrent callers queue up, but only for
     * [QUEUE_TIMEOUT_MS] ([ModelBusyException]); a reply that takes longer than
     * [GENERATION_TIMEOUT_MS] raises [ModelTimeoutException].
     */
    suspend fun generate(prompt: String): String = slot.run { engine ->
        Log.d(TAG, "Generating for prompt (${prompt.length} chars) using ${activeBackend?.name ?: "unknown"} backend")
        val startTime = System.currentTimeMillis()
        val result = engine.generateResponse(prompt)
        Log.d(TAG, "Generation done (${result.length} chars) in ${System.currentTimeMillis() - startTime}ms")
        result
    }

    /**
     * Get current backend status for display.
     */
    fun getStatus(): String {
        return if (isReady) {
            val backend = when (activeBackend) {
                LlmInference.Backend.GPU -> "GPU/NPU (Tensor G3)"
                LlmInference.Backend.CPU -> "CPU"
                else -> "Unknown"
            }
            "Ready - Using $backend backend"
        } else {
            "Not ready${loadError?.let { ": $it" } ?: ""}"
        }
    }

    /**
     * Build a simple chat-style prompt from a list of messages.
     * Works with Gemma instruct models.
     */
    fun buildChatPrompt(messages: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        for ((role, content) in messages) {
            when (role) {
                "system" -> sb.append("<start_of_turn>user\n[System: $content]\n<end_of_turn>\n")
                "user"   -> sb.append("<start_of_turn>user\n$content\n<end_of_turn>\n")
                "assistant" -> sb.append("<start_of_turn>model\n$content\n<end_of_turn>\n")
            }
        }
        sb.append("<start_of_turn>model\n")
        return sb.toString()
    }

    /** Unloads the model; a generation in progress finishes first, then the model is closed. */
    fun shutdown() {
        slot.close()
        activeBackend = null
    }
}
