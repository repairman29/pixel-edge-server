package com.d6.jarvis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootSequencerTest {

    @Test
    fun `restart cancels the running boot and tears it down before booting again`() = runTest {
        val seq = BootSequencer(this)
        val events = mutableListOf<String>()
        seq.restart(teardown = { events += "teardown1" }) {
            events += "boot1-start"
            try {
                awaitCancellation()
            } finally {
                events += "boot1-cancelled"
            }
        }
        runCurrent()
        seq.restart(teardown = { events += "teardown2" }) { events += "boot2" }
        advanceUntilIdle()
        assertEquals(listOf("teardown1", "boot1-start", "boot1-cancelled", "teardown2", "boot2"), events)
    }

    @Test
    fun `boots never overlap, even when a boot ignores cancellation for a while`() = runTest {
        val seq = BootSequencer(this)
        var active = 0
        var maxActive = 0
        val bootsDone = mutableListOf<Int>()
        repeat(3) { i ->
            seq.restart(teardown = {}) {
                active++
                maxActive = maxOf(maxActive, active)
                try {
                    delay(1_000)
                    bootsDone += i
                } finally {
                    active--
                }
            }
            runCurrent()
        }
        advanceUntilIdle()
        assertEquals(1, maxActive)
        assertEquals(listOf(2), bootsDone) // only the latest request finishes booting
    }

    @Test
    fun `rapid restarts run only the last boot`() = runTest {
        val seq = BootSequencer(this)
        val booted = mutableListOf<Int>()
        for (i in 1..5) seq.restart(teardown = {}) { booted += i }
        advanceUntilIdle()
        assertEquals(listOf(5), booted)
    }

    @Test
    fun `a failed boot does not block the next restart`() = runTest {
        val handlerSaw = CompletableDeferred<Throwable>()
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() +
                kotlinx.coroutines.test.StandardTestDispatcher(testScheduler) +
                kotlinx.coroutines.CoroutineExceptionHandler { _, e -> handlerSaw.complete(e) }
        )
        val seq = BootSequencer(scope)
        seq.restart(teardown = {}) { throw IllegalStateException("gateway exploded") }
        advanceUntilIdle()
        assertEquals("gateway exploded", handlerSaw.await().message)
        var booted = false
        seq.restart(teardown = {}) { booted = true }
        advanceUntilIdle()
        assertTrue(booted)
    }

    @Test
    fun `cancel stops the boot in progress`() = runTest {
        val seq = BootSequencer(this)
        var finished = false
        seq.restart(teardown = {}) { delay(1_000); finished = true }
        runCurrent()
        seq.cancel()
        advanceUntilIdle()
        assertFalse(finished)
    }
}
