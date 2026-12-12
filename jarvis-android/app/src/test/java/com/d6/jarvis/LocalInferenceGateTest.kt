package com.d6.jarvis

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The gate runs real blocking calls on real threads (that is the point: MediaPipe's
 * generateResponse cannot be interrupted), so these tests use small wall-clock timeouts.
 */
class LocalInferenceGateTest {

    private fun gate(timeoutMs: Long = 2_000) = LocalInferenceGate(timeoutMs = timeoutMs)

    /** Polls [cond] for up to [ms]: for effects that happen on the gate's worker thread. */
    private fun eventually(ms: Long = 3_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(10)
        }
        fail("condition not met within ${ms}ms")
    }

    @Test(timeout = 10_000)
    fun `returns the generation result`() = runBlocking {
        assertEquals("hi", gate().run { "hi" })
    }

    @Test(timeout = 10_000)
    fun `errors from the native call propagate and free the slot`() = runBlocking {
        val g = gate()
        try {
            g.run<String> { throw IllegalArgumentException("bad prompt") }
            fail("expected exception")
        } catch (e: IllegalArgumentException) {
            assertEquals("bad prompt", e.message)
        }
        assertFalse(g.inFlight)
        assertEquals("next", g.run { "next" })
    }

    @Test(timeout = 10_000)
    fun `a stuck generation times out for the caller without waiting for the native call`() = runBlocking {
        val g = gate(timeoutMs = 200)
        val release = CountDownLatch(1)
        val started = System.currentTimeMillis()
        try {
            g.run { release.await(5, TimeUnit.SECONDS); "late" }
            fail("expected timeout")
        } catch (e: InferenceTimeoutException) {
            assertEquals(200L, e.timeoutMs)
        }
        val waited = System.currentTimeMillis() - started
        assertTrue("caller waited ${waited}ms", waited < 2_000)
        // The native call is still running and still owns the slot.
        assertTrue(g.inFlight)
        assertEquals(1, g.timeouts)
        release.countDown()
        eventually { !g.inFlight }
        assertEquals("ok", g.run { "ok" })
    }

    @Test(timeout = 10_000)
    fun `no second native call starts while a timed-out one is still running`() = runBlocking {
        val g = gate(timeoutMs = 150)
        val release = CountDownLatch(1)
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val body: () -> String = {
            val now = concurrent.incrementAndGet()
            maxConcurrent.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                release.await(5, TimeUnit.SECONDS)
                "done"
            } finally {
                concurrent.decrementAndGet()
            }
        }
        try {
            g.run(body); fail("expected timeout")
        } catch (e: InferenceTimeoutException) {
        }
        // Second caller cannot get the slot before its own deadline: busy, not a second native call.
        try {
            g.run(body); fail("expected busy")
        } catch (e: InferenceBusyException) {
            assertEquals(150L, e.retryAfterMs)
        }
        assertEquals(1, maxConcurrent.get())
        release.countDown()
        eventually { !g.inFlight }
        assertEquals(1, maxConcurrent.get())
    }

    @Test(timeout = 10_000)
    fun `queued callers run one at a time and share one deadline`() = runBlocking {
        val g = gate(timeoutMs = 3_000)
        val active = AtomicInteger(0)
        val overlaps = AtomicInteger(0)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val results = (1..4).map { i ->
            async(Dispatchers.Default) {
                g.run {
                    if (active.incrementAndGet() > 1) overlaps.incrementAndGet()
                    Thread.sleep(50)
                    order.add(i)
                    active.decrementAndGet()
                    i
                }
            }
        }.awaitAll()
        assertEquals(listOf(1, 2, 3, 4), results)
        assertEquals(0, overlaps.get())
        assertEquals(4, order.size)
    }

    @Test(timeout = 10_000)
    fun `waiting in the queue counts against the deadline`() = runBlocking {
        val g = gate(timeoutMs = 400)
        val firstStarted = CountDownLatch(1)
        val first = async(Dispatchers.Default) {
            g.run { firstStarted.countDown(); Thread.sleep(300); "first" }
        }
        firstStarted.await(2, TimeUnit.SECONDS)
        // ~300 ms of waiting leaves ~100 ms for a 300 ms generation: it times out, not busy.
        try {
            g.run { Thread.sleep(300); "second" }
            fail("expected timeout")
        } catch (e: InferenceTimeoutException) {
        }
        assertEquals("first", first.await())
    }

    @Test(timeout = 10_000)
    fun `a cancelled caller does not leak the slot`() = runBlocking {
        val g = gate(timeoutMs = 5_000)
        val r = withTimeoutOrNull(100) { g.run { Thread.sleep(300); "x" } }
        assertEquals(null, r)
        eventually { !g.inFlight }
        assertEquals("again", g.run { "again" })
    }

    @Test(timeout = 10_000)
    fun `closeWhenIdle closes at once when idle and rejects new work until reopened`() = runBlocking {
        val g = gate()
        var closed = 0
        assertTrue(g.closeWhenIdle(graceMs = 500) { closed++ })
        assertEquals(1, closed)
        assertTrue(g.isClosed)
        try {
            g.run { "no" }; fail("expected closed")
        } catch (e: InferenceClosedException) {
        }
        g.reopen()
        assertEquals("yes", g.run { "yes" })
    }

    @Test(timeout = 10_000)
    fun `closeWhenIdle waits for a short generation to finish before closing`() = runBlocking {
        val g = gate()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val started = CountDownLatch(1)
        val gen = async(Dispatchers.Default) {
            g.run { started.countDown(); Thread.sleep(150); events.add("generated"); "x" }
        }
        started.await(2, TimeUnit.SECONDS)
        assertTrue(g.closeWhenIdle(graceMs = 2_000) { events.add("closed") })
        assertEquals("x", gen.await())
        assertEquals(listOf("generated", "closed"), events)
    }

    @Test(timeout = 10_000)
    fun `closeWhenIdle defers the close past the grace period instead of closing under a running call`() =
        runBlocking {
            val g = gate(timeoutMs = 5_000)
            val release = CountDownLatch(1)
            val events = Collections.synchronizedList(mutableListOf<String>())
            val started = CountDownLatch(1)
            val gen = async(Dispatchers.Default) {
                g.run { started.countDown(); release.await(5, TimeUnit.SECONDS); events.add("generated"); "x" }
            }
            started.await(2, TimeUnit.SECONDS)
            assertFalse(g.closeWhenIdle(graceMs = 100) { events.add("closed") })
            delay(100)
            assertEquals(emptyList<String>(), events)
            release.countDown()
            assertEquals("x", gen.await())
            eventually { events.size == 2 }
            assertEquals(listOf("generated", "closed"), events)
        }

    @Test(timeout = 10_000)
    fun `closeAsync never runs the close while a generation is in flight`() = runBlocking {
        val g = gate()
        val release = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val started = CountDownLatch(1)
        val gen = async(Dispatchers.Default) {
            g.run { started.countDown(); release.await(5, TimeUnit.SECONDS); events.add("generated"); "x" }
        }
        started.await(2, TimeUnit.SECONDS)
        val job = g.closeAsync { events.add("closed") }
        Thread.sleep(100)
        assertEquals(emptyList<String>(), events)
        release.countDown()
        gen.await()
        job.join()
        assertEquals(listOf("generated", "closed"), events)
    }

    @Test(timeout = 10_000)
    fun `a reload closes the old instance after the running generation, new work uses the slot`() = runBlocking {
        // Mirrors LlmEngine.initialize: closeAsync(old) then reopen() for the new instance.
        val g = gate()
        val release = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val started = CountDownLatch(1)
        val gen = async(Dispatchers.Default) {
            g.run { started.countDown(); release.await(5, TimeUnit.SECONDS); events.add("old generated"); "x" }
        }
        started.await(2, TimeUnit.SECONDS)
        val closing = g.closeAsync { events.add("old closed") }
        g.reopen()
        release.countDown()
        gen.await()
        closing.join()
        assertEquals("new", g.run { "new" })
        assertEquals(listOf("old generated", "old closed"), events)
    }

    @Test(timeout = 10_000)
    fun `busy and timeout exceptions explain themselves`() {
        assertTrue(InferenceBusyException(90_000).message!!.contains("retry in 90s"))
        assertTrue(InferenceTimeoutException(90_000).message!!.contains("90s"))
    }

    // ------------------------------------------------------------------ ModelLoadGate

    @Test
    fun `load gate is single flight`() {
        val g = ModelLoadGate()
        assertTrue(g.tryBegin())
        assertTrue(g.isLoading)
        assertFalse(g.tryBegin())
        g.end()
        assertFalse(g.isLoading)
        assertTrue(g.tryBegin())
    }

    @Test(timeout = 10_000)
    fun `runIfIdle skips a load while one is running and frees the slot after a failure`() = runBlocking {
        val g = ModelLoadGate()
        val loads = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = async(Dispatchers.Default) {
            g.runIfIdle { loads.incrementAndGet(); started.countDown(); release.await(5, TimeUnit.SECONDS) }
        }
        started.await(2, TimeUnit.SECONDS)
        assertFalse(g.runIfIdle { loads.incrementAndGet() })
        release.countDown()
        assertTrue(first.await())
        assertEquals(1, loads.get())

        try {
            g.runIfIdle { throw IllegalStateException("model file missing") }
            fail("expected exception")
        } catch (e: IllegalStateException) {
        }
        assertFalse(g.isLoading)
        assertTrue(g.runIfIdle { loads.incrementAndGet() })
        assertEquals(2, loads.get())
    }
}
