package com.d6.jarvis

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GatewayHealthMonitorTest {

    private fun monitor(results: ArrayDeque<Boolean>, changes: MutableList<Boolean>) = GatewayHealthMonitor(
        probe = { results.removeFirst() },
        onChange = { changes += it },
        backoff = Backoff(initialMs = 1_000, maxMs = 8_000, jitter = 0.0),
        healthyIntervalMs = 30_000
    )

    @Test
    fun `reports only transitions`() = runTest {
        val changes = mutableListOf<Boolean>()
        val m = monitor(ArrayDeque(listOf(true, true, false, false, true)), changes)
        repeat(5) { m.tick() }
        assertEquals(listOf(true, false, true), changes)
    }

    @Test
    fun `backs off while down and resets once up`() = runTest {
        val m = monitor(ArrayDeque(listOf(false, false, false, true, false)), mutableListOf())
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 30_000L, 1_000L), List(5) { m.tick() })
    }

    @Test
    fun `probe exceptions count as down`() = runTest {
        val changes = mutableListOf<Boolean>()
        val m = GatewayHealthMonitor(
            probe = { throw IllegalStateException("boom") },
            onChange = { changes += it },
            backoff = Backoff(initialMs = 1_000, maxMs = 1_000, jitter = 0.0)
        )
        assertEquals(1_000L, m.tick())
        assertEquals(listOf(false), changes)
    }

    @Test
    fun `run loop reconnects when gateway comes back`() = runTest {
        val changes = mutableListOf<Boolean>()
        val m = monitor(ArrayDeque(listOf(false, false, true) + List(10) { true }), changes)
        val job = launch { m.run() }
        runCurrent()                 // probe 1: down, wait 1s
        advanceTimeBy(1_001)         // probe 2: down, wait 2s
        advanceTimeBy(2_001)         // probe 3: up
        assertEquals(listOf(false, true), changes)
        assertEquals(true, m.lastKnown)
        job.cancel()
    }
}
