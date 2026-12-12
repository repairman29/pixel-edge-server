package com.d6.jarvis

import kotlin.random.Random

/**
 * Capped exponential backoff with optional jitter, used for reconnect loops
 * (gateway health probes, Telegram polling). Not thread-safe: own one per loop.
 */
class Backoff(
    private val initialMs: Long = 2_000L,
    private val maxMs: Long = 60_000L,
    private val factor: Double = 2.0,
    private val jitter: Double = 0.2,
    private val random: Random = Random.Default
) {
    init {
        require(initialMs > 0) { "initialMs must be > 0" }
        require(maxMs >= initialMs) { "maxMs must be >= initialMs" }
        require(factor >= 1.0) { "factor must be >= 1" }
        require(jitter in 0.0..1.0) { "jitter must be in [0, 1]" }
    }

    private var current = initialMs

    /** Number of delays handed out since the last [reset]. */
    var attempts = 0
        private set

    /** Returns the next delay and advances the schedule. */
    fun nextDelayMs(): Long {
        val base = current
        current = minOf(maxMs, (current * factor).toLong().coerceAtLeast(current))
        attempts++
        if (jitter == 0.0) return base
        val spread = base * jitter
        val jittered = base - spread + random.nextDouble() * 2 * spread
        return jittered.toLong().coerceIn(1L, maxMs)
    }

    fun reset() {
        current = initialMs
        attempts = 0
    }
}
