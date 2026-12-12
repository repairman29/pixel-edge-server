package com.d6.jarvis

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectLoopTest {

    class Conflict : Exception("409")

    private fun loop() = ReconnectLoop(
        backoff = Backoff(initialMs = 1_000, maxMs = 8_000, jitter = 0.0),
        conflictDelayMs = 45_000,
        isConflict = { it is Conflict },
        clock = { 0L }
    )

    private val fail: suspend () -> Unit = { throw IOException("network down") }
    private val ok: suspend () -> Unit = {}

    @Test
    fun `failures back off exponentially up to the cap instead of a fixed 5s`() = runTest {
        // Regression: TelegramBot retried every 5 s forever while Wi-Fi/Tailscale was down.
        val l = loop()
        val waits = List(6) { l.step(fail).ms }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L), waits)
        assertEquals(6, l.consecutiveFailures)
        assertEquals("network down", l.lastError)
    }

    @Test
    fun `success resets the schedule and clears the error`() = runTest {
        val l = loop()
        repeat(3) { l.step(fail) }
        assertEquals(0L, l.step(ok).ms)
        assertEquals(0, l.consecutiveFailures)
        assertNull(l.lastError)
        assertEquals(1_000L, l.step(fail).ms)
    }

    @Test
    fun `conflict waits the fixed delay and is not interruptible`() = runTest {
        val l = loop()
        val w = l.step { throw Conflict() }
        assertEquals(ReconnectLoop.Wait(45_000, interruptible = false), w)
        val sleeper = async { l.sleep(w) }
        runCurrent()
        l.wake()
        advanceTimeBy(44_000)
        runCurrent()
        assertFalse(sleeper.isCompleted)
        advanceTimeBy(1_001)
        assertFalse(sleeper.await())
    }

    @Test
    fun `network wake ends a backoff wait at once and resets the schedule`() = runTest {
        val l = loop()
        repeat(3) { l.step(fail) }               // next wait would be 8 s
        val w = l.step(fail)
        assertEquals(8_000L, w.ms)
        val sleeper = async { l.sleep(w) }
        runCurrent()
        advanceTimeBy(500)
        l.wake()                                 // Wi-Fi back
        runCurrent()
        assertTrue(sleeper.await())
        assertEquals(500L, currentTime)
        assertEquals(1_000L, l.step(fail).ms)    // schedule restarted
        assertEquals(1, l.wakeCount)
    }

    @Test
    fun `run retries until the op succeeds, with growing waits`() = runTest {
        val l = loop()
        val attemptsAt = mutableListOf<Long>()
        var calls = 0
        val job = launch {
            l.run(keepGoing = { calls < 5 }) {
                attemptsAt += currentTime
                calls++
                if (calls < 4) throw IOException("down")
            }
        }
        advanceTimeBy(60_000)
        runCurrent()
        job.join()
        // fail@0 (wait 1s), fail@1000 (2s), fail@3000 (4s), ok@7000, ok@7000
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 7_000L), attemptsAt)
    }

    @Test
    fun `diagnostics expose failures and next retry`() = runTest {
        val l = ReconnectLoop(backoff = Backoff(1_000, 8_000, jitter = 0.0), clock = { 10_000L })
        l.step(fail)
        val d = l.diagnostics()
        assertEquals(1, d.getInt("consecutive_failures"))
        assertEquals(11_000L, d.getLong("next_retry_at_ms"))
        assertEquals("network down", d.getString("last_error"))
    }
}
