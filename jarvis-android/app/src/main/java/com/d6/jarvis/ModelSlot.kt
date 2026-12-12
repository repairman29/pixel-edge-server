package com.d6.jarvis

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** No model is loaded (never loaded, or unloaded by close()). */
class ModelNotLoadedException : IllegalStateException("LLM not initialized")

/** The model is busy with another generation and the caller's queue wait ran out. */
class ModelBusyException(val retryAfterMs: Long) :
    RuntimeException("Local model busy with another request; retry in ${(retryAfterMs + 999) / 1000}s")

/** The generation did not finish in time. It keeps running (native calls can't be interrupted). */
class ModelTimeoutException(val timeoutMs: Long) :
    RuntimeException("Local model did not answer within ${timeoutMs / 1000}s")

/**
 * Owns one native model (MediaPipe LlmInference in production) and makes its lifecycle safe:
 *
 *  - **Never closes the model while a generation is running on it.** close()/replace defer the
 *    native close until the generation finishes. Closing mid-generation crashes the process
 *    (use-after-free in native code); the old LlmEngine read the handle outside its lock, so
 *    shutdown() or a reload during a reply could do exactly that.
 *  - **One load at a time** ([load] returns [LoadResult.ALREADY_LOADING] instead of starting a
 *    second load). A model loaded after [close] was called is closed at once, not installed.
 *  - **Bounded waits.** One generation at a time; a caller waits at most [queueTimeoutMs] for its
 *    turn ([ModelBusyException]) and at most [generationTimeoutMs] for the answer
 *    ([ModelTimeoutException]). A timed-out generation keeps the slot until it really ends, so
 *    the model is never used concurrently.
 *
 * Generations run in this slot's own [scope], not the caller's: cancelling a caller (an HTTP
 * client hanging up, the service scope being cancelled) never cancels a native call half-way.
 */
class ModelSlot<M : Any>(
    private val closeModel: (M) -> Unit,
    private val queueTimeoutMs: Long = 30_000L,
    private val generationTimeoutMs: Long = 120_000L,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
) {
    enum class LoadResult { LOADED, ALREADY_LOADING, DISCARDED }

    private val permit = Semaphore(1)
    private val loading = AtomicBoolean(false)
    private val lock = Any()

    private var model: M? = null
    private var inUse: M? = null
    private val closeWhenIdle = mutableListOf<M>()
    /** Bumped by [close]; a load that started in an older epoch is discarded. */
    private var epoch = 0L

    val isLoaded: Boolean get() = synchronized(lock) { model != null }
    val isLoading: Boolean get() = loading.get()
    val isBusy: Boolean get() = synchronized(lock) { inUse != null }

    /** Number of models whose close is waiting for a generation to end (for tests/diagnostics). */
    val pendingCloses: Int get() = synchronized(lock) { closeWhenIdle.size }

    /**
     * Loads a model with [factory] and installs it, retiring the previous one. Only one load runs
     * at a time. Exceptions from [factory] propagate (the previous model stays installed).
     */
    suspend fun load(factory: suspend () -> M): LoadResult {
        if (!loading.compareAndSet(false, true)) return LoadResult.ALREADY_LOADING
        try {
            val startEpoch = synchronized(lock) { epoch }
            val fresh = factory()
            var installed = false
            val old: M? = synchronized(lock) {
                if (epoch != startEpoch) {
                    null
                } else {
                    installed = true
                    model.also { model = fresh }
                }
            }
            if (!installed) {
                safeClose(fresh) // close() ran while loading: don't leak the new native model
                return LoadResult.DISCARDED
            }
            old?.let { retire(it) }
            return LoadResult.LOADED
        } finally {
            loading.set(false)
        }
    }

    /**
     * Runs [block] on the loaded model, serialized with every other call.
     * @throws ModelNotLoadedException when no model is loaded
     * @throws ModelBusyException when the turn didn't come within queueTimeoutMs
     * @throws ModelTimeoutException when the answer didn't come within generationTimeoutMs
     */
    suspend fun <R> run(block: suspend (M) -> R): R {
        if (!isLoaded) throw ModelNotLoadedException()
        withTimeoutOrNull(queueTimeoutMs) { permit.acquire() }
            ?: throw ModelBusyException(queueTimeoutMs)
        val m: M = synchronized(lock) {
            val current = model
            if (current != null) inUse = current
            current
        } ?: run {
            permit.release()
            throw ModelNotLoadedException()
        }
        val job = scope.async {
            try {
                block(m)
            } finally {
                val toClose = synchronized(lock) {
                    inUse = null
                    val pending = closeWhenIdle.toList()
                    closeWhenIdle.clear()
                    pending
                }
                toClose.forEach { safeClose(it) }
                permit.release()
            }
        }
        return withTimeoutOrNull(generationTimeoutMs) { job.await() }
            ?: throw ModelTimeoutException(generationTimeoutMs)
    }

    /** Unloads the model. Safe while a generation runs: the native close happens when it ends. */
    fun close() {
        val m = synchronized(lock) {
            epoch++
            val current = model
            model = null
            current
        }
        m?.let { retire(it) }
    }

    private fun retire(m: M) {
        val closeNow = synchronized(lock) {
            if (inUse === m) {
                closeWhenIdle += m
                false
            } else {
                true
            }
        }
        if (closeNow) safeClose(m)
    }

    private fun safeClose(m: M) {
        try {
            closeModel(m)
        } catch (_: Exception) {
            // Closing must never take the service down.
        }
    }
}
