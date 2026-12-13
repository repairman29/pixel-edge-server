package com.d6.jarvis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelSlotTest {

    class FakeModel(val id: Int) {
        var closed = false
        var closedAtMs = -1L
    }

    private val closeLog = mutableListOf<Int>()

    private fun TestScope.slot(
        queueMs: Long = 1_000,
        genMs: Long = 5_000,
        // Own supervisor scope on the test scheduler, like production (not backgroundScope, whose
        // work advanceUntilIdle() skips and whose failures fail the test).
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        close: (FakeModel) -> Unit = {}
    ) = ModelSlot<FakeModel>(
        closeModel = {
            close(it)
            it.closed = true
            it.closedAtMs = currentTime
            closeLog += it.id
        },
        queueTimeoutMs = queueMs,
        generationTimeoutMs = genMs,
        scope = scope
    )

    private suspend inline fun <reified T : Throwable> assertThrowsSuspend(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError("expected ${T::class.simpleName}, got $e", e)
        }
        fail("expected ${T::class.simpleName}")
        throw IllegalStateException()
    }

    @Test
    fun `run before load fails cleanly`() = runTest {
        val s = slot()
        assertThrowsSuspend<IllegalStateException> { s.run { "x" } }
        assertFalse(s.isLoaded)
    }

    @Test
    fun `run returns the block result on the loaded model`() = runTest {
        val s = slot()
        assertEquals(ModelSlot.LoadResult.LOADED, s.load { FakeModel(1) })
        assertTrue(s.isLoaded)
        assertEquals("model 1", s.run { "model ${it.id}" })
        assertFalse(s.isBusy)
    }

    @Test
    fun `generations are serialized and a waiting caller gives up after the queue timeout`() = runTest {
        val s = slot(queueMs = 1_000, genMs = 60_000)
        s.load { FakeModel(1) }
        var running = 0
        var maxRunning = 0
        val first = async {
            s.run {
                running++; maxRunning = maxOf(maxRunning, running)
                delay(3_000)
                running--
                "first"
            }
        }
        runCurrent()
        assertTrue(s.isBusy)
        val second = async { runCatching { s.run { "second" } } }
        advanceTimeBy(1_001)
        val busy = second.await().exceptionOrNull()
        assertTrue("expected busy, got $busy", busy is ModelBusyException)
        assertEquals(1_000, (busy as ModelBusyException).retryAfterMs)
        assertEquals("first", first.await())
        assertEquals(1, maxRunning)
        // A caller that fits inside the queue window waits its turn instead of failing.
        val third = async { s.run { delay(500); "third" } }
        val fourth = async { s.run { "fourth" } }
        assertEquals("third", third.await())
        assertEquals("fourth", fourth.await())
    }

    @Test
    fun `a slow generation times out for the caller but keeps the model until it ends`() = runTest {
        val s = slot(queueMs = 100, genMs = 2_000)
        s.load { FakeModel(1) }
        val finished = CompletableDeferred<Unit>()
        val slow = async {
            runCatching { s.run { delay(10_000); finished.complete(Unit); "late" } }
        }
        advanceTimeBy(2_001)
        val err = slow.await().exceptionOrNull()
        assertTrue("expected timeout, got $err", err is ModelTimeoutException)
        assertEquals(2_000, (err as ModelTimeoutException).timeoutMs)
        // Still running natively: the model is busy and nobody else may use it yet.
        assertTrue(s.isBusy)
        assertTrue(runCatching { s.run { "x" } }.exceptionOrNull() is ModelBusyException)
        advanceUntilIdle()
        assertTrue(finished.isCompleted)
        assertFalse(s.isBusy)
        assertEquals("ok", s.run { "ok" })
    }

    @Test
    fun `close during a generation defers the native close until it ends`() = runTest {
        val s = slot(genMs = 60_000)
        val model = FakeModel(1)
        s.load { model }
        val reply = async { s.run { delay(4_000); "done" } }
        advanceTimeBy(1_000)
        s.close()
        assertFalse(s.isLoaded)
        assertFalse("closed while generating", model.closed)
        assertEquals(1, s.pendingCloses)
        assertEquals("done", reply.await())
        assertTrue(model.closed)
        assertEquals(4_000, model.closedAtMs)
        assertEquals(0, s.pendingCloses)
        assertThrowsSuspend<IllegalStateException> { s.run { "after close" } }
    }

    @Test
    fun `close when idle closes at once and is idempotent`() = runTest {
        val s = slot()
        s.load { FakeModel(1) }
        s.close()
        s.close()
        assertEquals(listOf(1), closeLog)
    }

    @Test
    fun `only one load runs at a time`() = runTest {
        val s = slot()
        val gate = CompletableDeferred<Unit>()
        val first = async { s.load { gate.await(); FakeModel(1) } }
        runCurrent()
        assertTrue(s.isLoading)
        assertEquals(ModelSlot.LoadResult.ALREADY_LOADING, s.load { FakeModel(2) })
        gate.complete(Unit)
        assertEquals(ModelSlot.LoadResult.LOADED, first.await())
        assertFalse(s.isLoading)
        assertEquals(1, s.run { it.id })
        assertTrue(closeLog.isEmpty())
    }

    @Test
    fun `a model that finishes loading after close is discarded, not leaked`() = runTest {
        val s = slot()
        val gate = CompletableDeferred<Unit>()
        val late = FakeModel(7)
        val load = async { s.load { gate.await(); late } }
        runCurrent()
        s.close() // service shutting down mid-load
        gate.complete(Unit)
        assertEquals(ModelSlot.LoadResult.DISCARDED, load.await())
        assertTrue(late.closed)
        assertFalse(s.isLoaded)
        // A later load works again.
        assertEquals(ModelSlot.LoadResult.LOADED, s.load { FakeModel(8) })
    }

    @Test
    fun `reload closes the old model, deferring while it is generating`() = runTest {
        val s = slot(genMs = 60_000)
        val old = FakeModel(1)
        s.load { old }
        s.load { FakeModel(2) }
        assertTrue(old.closed)

        val busyOld = s.run { it } // model 2
        val reply = async { s.run { delay(1_000); it.id } }
        runCurrent()
        s.load { FakeModel(3) }
        assertFalse(busyOld.closed)
        assertEquals(2, reply.await())
        assertTrue(busyOld.closed)
        assertEquals(3, s.run { it.id })
    }

    @Test
    fun `a failed load keeps the previous model and allows another try`() = runTest {
        val s = slot()
        s.load { FakeModel(1) }
        assertThrowsSuspend<IllegalStateException> { s.load { throw IllegalStateException("bad file") } }
        assertFalse(s.isLoading)
        assertEquals(1, s.run { it.id })
        assertEquals(ModelSlot.LoadResult.LOADED, s.load { FakeModel(2) })
    }

    @Test
    fun `cancelling the caller does not cancel the native generation`() = runTest {
        val s = slot(genMs = 60_000)
        val model = FakeModel(1)
        s.load { model }
        var completed = false
        val caller = launch { s.run { delay(2_000); completed = true } }
        advanceTimeBy(500)
        caller.cancel() // e.g. the HTTP client hung up
        s.close()
        advanceTimeBy(100)
        assertFalse("closed while the native call still runs", model.closed)
        advanceUntilIdle()
        assertTrue(completed)
        assertTrue(model.closed)
    }

    @Test
    fun `errors from the block propagate and release the slot`() = runTest {
        val s = slot()
        s.load { FakeModel(1) }
        assertThrowsSuspend<IllegalArgumentException> { s.run { throw IllegalArgumentException("boom") } }
        assertFalse(s.isBusy)
        assertEquals("next", s.run { "next" })
    }

    @Test
    fun `a throwing close never escapes`() = runTest {
        val s = slot(close = { throw RuntimeException("native close failed") })
        s.load { FakeModel(1) }
        s.close()
        assertFalse(s.isLoaded)
    }

    @Test
    fun `a turn that arrives exactly at the queue timeout never leaks the slot`() = runTest {
        // The running generation ends at (or around) the instant the waiter's queue wait runs
        // out. Whatever wins, the waiter either gets the model or gives the permit back: the
        // slot must never be left permanently busy.
        for (offset in -3L..3L) {
            val s = slot(queueMs = 1_000, genMs = 60_000)
            s.load { FakeModel(1) }
            val first = async { s.run { delay(1_000 + offset); "first" } }
            runCurrent()
            val second = async { runCatching { s.run { "second" } } }
            advanceUntilIdle()
            assertEquals("first", first.await())
            val r = second.await()
            assertTrue("offset $offset: $r", r.isSuccess || r.exceptionOrNull() is ModelBusyException)
            assertFalse("offset $offset: slot still busy", s.isBusy)
            val later = async { runCatching { s.run { "later" } } }
            advanceTimeBy(500)
            runCurrent()
            assertEquals("offset $offset: slot leaked", "later", later.await().getOrNull())
        }
    }

    @Test
    fun `callers cancelled while queued give their turn back`() = runTest {
        val s = slot(queueMs = 10_000, genMs = 60_000)
        s.load { FakeModel(1) }
        val first = async { s.run { delay(1_000); "first" } }
        runCurrent()
        val queued = List(20) { launch { s.run { "never" } } }
        advanceTimeBy(100)
        queued.forEach { it.cancel() } // e.g. 20 HTTP clients hung up while waiting
        assertEquals("first", first.await())
        val next = async { s.run { "next" } }
        advanceTimeBy(10)
        runCurrent()
        assertTrue(next.isCompleted)
        assertEquals("next", next.await())
    }
}
