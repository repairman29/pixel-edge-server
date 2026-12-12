package com.d6.jarvis

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** The local model is still busy with an earlier generation; try again later. */
class InferenceBusyException(val retryAfterMs: Long) :
    Exception("Local model busy with another request; retry in ${PowerGuard.retryAfterSeconds(retryAfterMs)}s")

/** A local generation ran past its deadline. The caller gets this; the native call finishes in the background. */
class InferenceTimeoutException(val timeoutMs: Long) :
    Exception("Local inference timed out after ${timeoutMs / 1000}s")

/** The engine is shutting down (or shut down); no new generations are admitted. */
class InferenceClosedException : IllegalStateException("Local model is shutting down")

/**
 * Serializes on-device generation, bounds how long a caller waits, and makes shutdown safe.
 *
 * MediaPipe's `generateResponse` is a blocking native call that cannot be interrupted. A plain
 * `withTimeout { withContext(IO) { generate() } }` does not return early: `withContext` waits for
 * its block. So the blocking call runs in [workerScope] and the caller only waits on its result:
 *
 *  - At most one native generation runs at a time (the mutex stays held until it really ends),
 *    so a timed-out request never lets a second native call pile onto a stuck one.
 *  - Waiting for the slot and the generation share one deadline ([timeoutMs]). Not getting the slot
 *    in time is [InferenceBusyException] (→ HTTP 503 + Retry-After); a generation that overruns is
 *    [InferenceTimeoutException] (→ HTTP 504).
 *  - [closeWhenIdle] never closes the engine under a running native call (use-after-free in native
 *    code kills the process; it cannot be caught). If a call is still running when the grace period
 *    ends, the close is deferred until that call returns.
 */
class LocalInferenceGate(
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    companion object {
        /** The gateway gives up on Jarvis after 15 s and Telegram users after ~1–2 min. */
        const val DEFAULT_TIMEOUT_MS = 90_000L
        const val DEFAULT_CLOSE_GRACE_MS = 5_000L
    }

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val workerScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    @Volatile
    var inFlight: Boolean = false
        private set

    @Volatile
    var timeouts: Int = 0
        private set

    val isClosed: Boolean get() = closed.get()

    /** Re-admit generations after a (re)load. */
    fun reopen() = closed.set(false)

    suspend fun <T> run(blocking: () -> T): T {
        if (closed.get()) throw InferenceClosedException()
        val deadline = nowMs() + timeoutMs
        val owner = Any()

        val got = withTimeoutOrNull(timeoutMs) { mutex.lock(owner); true }
        if (got == null) {
            // withTimeoutOrNull can time out after lock() succeeded: never leak the slot.
            if (mutex.holdsLock(owner)) mutex.unlock(owner)
            timeouts++
            throw InferenceBusyException(timeoutMs)
        }
        if (closed.get()) {
            mutex.unlock(owner)
            throw InferenceClosedException()
        }

        inFlight = true
        val job = workerScope.async {
            try {
                blocking()
            } finally {
                inFlight = false
                mutex.unlock(owner)
            }
        }
        val remaining = (deadline - nowMs()).coerceAtLeast(1L)
        val result = withTimeoutOrNull(remaining) { Result.success(job.await()) }
        if (result == null) {
            timeouts++
            throw InferenceTimeoutException(timeoutMs)
        }
        return result.getOrThrow()
    }

    /**
     * Stop admitting generations and run [close] once no native call is in flight.
     * Returns true when [close] ran before returning; false when it was deferred until the
     * in-flight generation returns.
     */
    suspend fun closeWhenIdle(graceMs: Long = DEFAULT_CLOSE_GRACE_MS, close: () -> Unit): Boolean {
        closed.set(true)
        val owner = Any()
        val got = withTimeoutOrNull(graceMs) { mutex.lock(owner); true }
        if (got == null) {
            if (mutex.holdsLock(owner)) {
                runClose(owner, close)
                return true
            }
            workerScope.launch {
                mutex.lock(owner)
                runClose(owner, close)
            }
            return false
        }
        runClose(owner, close)
        return true
    }

    /**
     * Non-suspending [closeWhenIdle] for lifecycle callbacks on the main thread (no ANR risk):
     * stops admitting generations now and closes once the in-flight generation, if any, returns.
     */
    fun closeAsync(close: () -> Unit): Job {
        closed.set(true)
        val owner = Any()
        return workerScope.launch {
            mutex.lock(owner)
            runClose(owner, close)
        }
    }

    private fun runClose(owner: Any, close: () -> Unit) {
        try {
            close()
        } finally {
            mutex.unlock(owner)
        }
    }
}

/**
 * At most one model load at a time: a second `/load-model` or `!use local` while a load is
 * running is a no-op instead of a second native LlmInference (which leaks GPU/NPU memory).
 */
class ModelLoadGate {
    private val loading = AtomicBoolean(false)

    val isLoading: Boolean get() = loading.get()

    /** Claims the load slot; false when a load is already running. Pair with [end]. */
    fun tryBegin(): Boolean = loading.compareAndSet(false, true)

    fun end() = loading.set(false)

    /** Runs [load] unless a load is already in progress. Returns false when it was skipped. */
    suspend fun runIfIdle(load: suspend () -> Unit): Boolean {
        if (!tryBegin()) return false
        try {
            load()
        } finally {
            end()
        }
        return true
    }
}
