package com.d6.jarvis

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Wraps MediaPipe LlmInference with dual backend support (CPU & GPU/NPU).
 * Auto-detects and uses GPU/NPU when available, falls back to CPU.
 *
 * Thread-safety and timeouts go through [LocalInferenceGate]: one native generation at a time,
 * a deadline for callers ([InferenceBusyException] / [InferenceTimeoutException]), and the
 * native instance is never closed under a running generation (reload and shutdown wait for it).
 * Loads are serialized; [loadGate] lets callers skip a load that is already running.
 */
class LlmEngine(
    private val context: Context,
    private val gate: LocalInferenceGate = LocalInferenceGate()
) : LocalModel {

    companion object {
        private const val TAG = "LlmEngine"
        const val DEFAULT_MODEL_PATH = "/data/local/tmp/llm/model.task"
        const val MAX_TOKENS = 512
        
        enum class BackendPreference {
            AUTO,      // Try GPU first, fallback to CPU
            CPU,       // Force CPU only
            GPU        // Force GPU/NPU only
        }
    }

    @Volatile
    private var llm: LlmInference? = null
    private val loadMutex = Mutex()

    /** Single-flight guard for callers that start loads in the background (`/load-model`, `!use local`). */
    val loadGate = ModelLoadGate()

    @Volatile
    override var isReady = false
        private set

    @Volatile
    override var loadError: String? = null
        private set

    @Volatile
    var activeBackend: LlmInference.Backend? = null
        private set

    /**
     * Load the model with automatic backend detection.
     * Uses GPU/NPU if available, otherwise falls back to CPU.
     */
    suspend fun initialize(
        modelPath: String = DEFAULT_MODEL_PATH,
        preference: BackendPreference = BackendPreference.AUTO
    ) = loadMutex.withLock {
        withContext(Dispatchers.IO) {
            Log.d(TAG, "Loading model from $modelPath with preference: $preference")
            // Retire the old instance first; it is closed only once no generation uses it.
            releaseCurrent()
            loadError = null

            when (preference) {
                BackendPreference.CPU -> initializeWithBackend(modelPath, LlmInference.Backend.CPU)
                BackendPreference.GPU -> initializeWithBackend(modelPath, LlmInference.Backend.GPU)
                BackendPreference.AUTO -> initializeAuto(modelPath)
            }
            // A GPU attempt that failed before the CPU fallback succeeded leaves no stale error.
            loadError = null
            gate.reopen()
        }
    }

    /** Marks the engine unloaded and closes the current native instance once it is idle. */
    private fun releaseCurrent() {
        val old = llm
        llm = null
        isReady = false
        activeBackend = null
        gate.closeAsync { old?.close() }
    }

    /**
     * Try GPU/NPU first, then fallback to CPU.
     */
    private fun initializeAuto(modelPath: String) {
        // Try GPU/NPU first
        try {
            Log.d(TAG, "Attempting to initialize with GPU/NPU backend...")
            initializeWithBackend(modelPath, LlmInference.Backend.GPU)
            Log.d(TAG, "Successfully initialized with GPU/NPU backend")
            return
        } catch (e: Exception) {
            Log.w(TAG, "GPU/NPU initialization failed: ${e.message}, falling back to CPU")
        }

        // Fallback to CPU
        try {
            Log.d(TAG, "Attempting to initialize with CPU backend...")
            initializeWithBackend(modelPath, LlmInference.Backend.CPU)
            Log.d(TAG, "Successfully initialized with CPU backend")
        } catch (e: Exception) {
            loadError = "Failed to initialize with both GPU and CPU: ${e.message}"
            Log.e(TAG, loadError!!, e)
            throw e
        }
    }

    /**
     * Initialize with specific backend.
     */
    private fun initializeWithBackend(modelPath: String, backend: LlmInference.Backend) {
        try {
            Log.d(TAG, "Configuring for ${if (backend == LlmInference.Backend.GPU) "GPU/NPU" else "CPU"} execution")

            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelPath)
                .setMaxTokens(MAX_TOKENS)
                .setPreferredBackend(backend)
                .build()

            llm = LlmInference.createFromOptions(context, options)
            activeBackend = backend
            isReady = true
            
            val backendName = when (backend) {
                LlmInference.Backend.GPU -> "GPU/NPU"
                LlmInference.Backend.CPU -> "CPU"
                else -> "UNKNOWN"
            }
            Log.d(TAG, "Model loaded successfully with $backendName backend")
            
        } catch (e: Exception) {
            loadError = "Failed to initialize with ${backend.name}: ${e.message}"
            Log.e(TAG, loadError!!, e)
            throw e
        }
    }

    /**
     * Generate a response for [prompt]. One native generation at a time; waiting for the slot
     * and generating share [LocalInferenceGate.timeoutMs]. See [LocalModel.generate] for errors.
     */
    override suspend fun generate(prompt: String): String {
        if (!isReady) throw IllegalStateException("LLM not initialized")
        return gate.run {
            // Read under the gate: a reload/shutdown cannot close this instance mid-call.
            val engine = llm ?: throw IllegalStateException("LLM not initialized")
            Log.d(TAG, "Generating for prompt (${prompt.length} chars) using ${activeBackend?.name ?: "unknown"} backend")
            val startTime = System.currentTimeMillis()
            val result = engine.generateResponse(prompt)
            Log.d(TAG, "Generation done (${result.length} chars) in ${System.currentTimeMillis() - startTime}ms")
            result
        }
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
     * Gemma chat prompt from (role, content) pairs; see [ChatPrompt.build]. Never empty: with no
     * usable message it is an empty model turn.
     */
    fun buildChatPrompt(messages: List<Pair<String, String>>): String =
        ChatPrompt.build(messages) ?: "<start_of_turn>model\n"

    /**
     * Stops admitting generations and frees the native model once any running generation
     * returns. Does not block (safe from Service.onDestroy on the main thread).
     */
    fun shutdown() {
        releaseCurrent()
    }
}
