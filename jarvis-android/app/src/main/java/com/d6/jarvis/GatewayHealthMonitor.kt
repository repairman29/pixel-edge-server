package com.d6.jarvis

import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Keeps probing the gateway so Jarvis notices when it goes away and, more
 * importantly, when it comes back. Without this the app decided once at boot
 * and stayed on the fallback path until restarted.
 *
 * While the gateway is up it is probed every [healthyIntervalMs]; while it is
 * down the probe interval follows [backoff] so a dead gateway is not hammered.
 * [onChange] fires only on transitions (and once for the very first probe).
 */
class GatewayHealthMonitor(
    private val probe: suspend () -> Boolean,
    private val onChange: suspend (available: Boolean) -> Unit,
    private val backoff: Backoff = Backoff(initialMs = 2_000L, maxMs = 60_000L),
    private val healthyIntervalMs: Long = 30_000L
) {
    @Volatile
    var lastKnown: Boolean? = null
        private set

    /** Runs one probe, reports a transition if any, and returns the delay before the next probe. */
    suspend fun tick(): Long {
        val available = try {
            probe()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (available != lastKnown) {
            lastKnown = available
            onChange(available)
        }
        return if (available) {
            backoff.reset()
            healthyIntervalMs
        } else {
            backoff.nextDelayMs()
        }
    }

    /** Probes forever until the calling coroutine is cancelled. */
    suspend fun run() {
        while (coroutineContext.isActive) {
            delay(tick())
        }
    }
}
