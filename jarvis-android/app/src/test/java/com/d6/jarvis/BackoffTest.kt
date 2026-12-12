package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffTest {

    @Test
    fun `grows exponentially and caps`() {
        val b = Backoff(initialMs = 1_000, maxMs = 5_000, factor = 2.0, jitter = 0.0)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L), List(5) { b.nextDelayMs() })
        assertEquals(5, b.attempts)
    }

    @Test
    fun `reset starts over`() {
        val b = Backoff(initialMs = 100, maxMs = 1_000, jitter = 0.0)
        b.nextDelayMs(); b.nextDelayMs()
        b.reset()
        assertEquals(100L, b.nextDelayMs())
        assertEquals(1, b.attempts)
    }

    @Test
    fun `jitter stays within bounds`() {
        val b = Backoff(initialMs = 1_000, maxMs = 1_000, jitter = 0.2, random = Random(42))
        repeat(200) {
            val d = b.nextDelayMs()
            assertTrue("delay $d", d in 800L..1_000L)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects max below initial`() {
        Backoff(initialMs = 10, maxMs = 5)
    }
}
