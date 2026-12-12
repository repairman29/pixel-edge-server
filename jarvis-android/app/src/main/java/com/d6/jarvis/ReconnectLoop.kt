package com.d6.jarvis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.coroutineContext

/**
 * Runs one network operation over and over (e.g. a Telegram long poll) and decides how long to
 * wait after each failure. Pure (no Android imports) so the policy is unit-tested.
 *
 * - Success: run again immediately, reset the backoff.
 * - Failure: wait [backoff] (capped exponential with jitter), so a dropped Wi-Fi / Tailscale link
 *   is not hammered every few seconds for hours. The old Telegram loop retried every 5 s forever.
 * - [isConflict] failures (Telegram 409: another client polls the same token) wait a fixed
 *   [conflictDelayMs]; a network change does not cut that wait short.
 * - [wake]: call when connectivity comes back or changes (Wi-Fi <-> cellular, VPN up/down). It ends
 *   the current backoff wait at once and resets the schedule, so the bot reconnects within
 *   seconds of the network returning instead of after up to [Backoff.maxMs].
 */
class ReconnectLoop(
    private val backoff: Backoff = Backoff(initialMs = 2_000L, maxMs = 60_000L),
    private val conflictDelayMs: Long = 45_000L,
    private val isConflict: (Throwable) -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val onFailure: (error: Throwable, delayMs: Long) -> Unit = { _, _ -> }
) {
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    @Volatile var consecutiveFailures = 0
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastOkAtMs: Long? = null
        private set
    @Volatile var nextRetryAtMs: Long? = null
        private set
    @Volatile var wakeCount = 0
        private set

    /** Network came back or changed: retry now. Safe to call from any thread. */
    fun wake() {
        wakeCount++
        wakeups.trySend(Unit)
    }

    /**
     * Runs [op] once. Returns how long to wait before the next attempt (0 after a success) and
     * whether that wait may be interrupted by [wake].
     */
    suspend fun step(op: suspend () -> Unit): Wait {
        try {
            op()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            consecutiveFailures++
            lastError = e.message ?: e.javaClass.simpleName
            val wait = if (isConflict(e)) Wait(conflictDelayMs, interruptible = false)
                       else Wait(backoff.nextDelayMs(), interruptible = true)
            nextRetryAtMs = clock() + wait.ms
            onFailure(e, wait.ms)
            return wait
        }
        consecutiveFailures = 0
        lastError = null
        lastOkAtMs = clock()
        nextRetryAtMs = null
        backoff.reset()
        return Wait(0L, interruptible = true)
    }

    /** Sleeps for [wait]; returns true if a [wake] ended it early (and resets the backoff). */
    suspend fun sleep(wait: Wait): Boolean {
        if (wait.ms <= 0L) return false
        if (!wait.interruptible) {
            kotlinx.coroutines.delay(wait.ms)
            wakeups.tryReceive() // a network change during a 409 wait is irrelevant
            return false
        }
        val woke = withTimeoutOrNull(wait.ms) { wakeups.receive() } != null
        if (woke) {
            backoff.reset()
            nextRetryAtMs = null
        }
        return woke
    }

    /** Loops until the calling coroutine is cancelled or [keepGoing] returns false. */
    suspend fun run(keepGoing: () -> Boolean = { true }, op: suspend () -> Unit) {
        while (coroutineContext.isActive && keepGoing()) {
            sleep(step(op))
        }
    }

    fun diagnostics(): JSONObject = JSONObject().apply {
        put("consecutive_failures", consecutiveFailures)
        put("last_error", lastError ?: JSONObject.NULL)
        put("last_ok_at_ms", lastOkAtMs ?: JSONObject.NULL)
        put("next_retry_at_ms", nextRetryAtMs ?: JSONObject.NULL)
        put("network_wakeups", wakeCount)
    }

    data class Wait(val ms: Long, val interruptible: Boolean)
}
