package com.d6.jarvis

import com.d6.jarvis.ServiceLifecycle.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ServiceLifecycleTest {

    private val start = ServiceLifecycle.ACTION_START
    private val stop = ServiceLifecycle.ACTION_STOP

    @Test
    fun `first START boots`() {
        val l = ServiceLifecycle()
        assertEquals(ServiceLifecycle.Plan(Action.BOOT, restartedAfterCrash = false), l.onStartCommand(start))
        assertEquals(ServiceLifecycle.State.RUNNING, l.state)
        assertEquals(1, l.boots)
    }

    @Test
    fun `sticky restart with a null intent boots from saved settings`() {
        val l = ServiceLifecycle()
        val plan = l.onStartCommand(null)
        assertEquals(Action.BOOT, plan.action)
        assertTrue(plan.restartedAfterCrash)
        assertEquals(ServiceLifecycle.State.RUNNING, l.state)
    }

    @Test
    fun `second START while running reconfigures instead of booting twice`() {
        val l = ServiceLifecycle()
        l.onStartCommand(start)
        assertEquals(Action.RECONFIGURE, l.onStartCommand(start).action)
        assertEquals(Action.RECONFIGURE, l.onStartCommand(start).action)
        assertEquals(1, l.boots)
    }

    @Test
    fun `a null intent while already running is ignored`() {
        val l = ServiceLifecycle()
        l.onStartCommand(start)
        assertEquals(Action.IGNORE, l.onStartCommand(null).action)
        assertEquals(1, l.boots)
    }

    @Test
    fun `STOP then onDestroy shuts down exactly once`() {
        val l = ServiceLifecycle()
        l.onStartCommand(start)
        assertEquals(Action.SHUTDOWN, l.onStartCommand(stop).action)
        assertEquals(Action.STOP_SELF, l.onStartCommand(stop).action)
        assertFalse(l.onDestroy())
        assertEquals(ServiceLifecycle.State.STOPPED, l.state)
    }

    @Test
    fun `onDestroy without STOP shuts down (system kill of a running service)`() {
        val l = ServiceLifecycle()
        l.onStartCommand(start)
        assertTrue(l.onDestroy())
        assertFalse(l.onDestroy())
    }

    @Test
    fun `onDestroy before any start does nothing`() {
        assertFalse(ServiceLifecycle().onDestroy())
    }

    @Test
    fun `STOP before START only stops the service`() {
        val l = ServiceLifecycle()
        assertEquals(Action.STOP_SELF, l.onStartCommand(stop).action)
        assertEquals(ServiceLifecycle.State.IDLE, l.state)
    }

    @Test
    fun `START after STOP on the same instance boots again`() {
        val l = ServiceLifecycle()
        l.onStartCommand(start)
        l.onStartCommand(stop)
        val plan = l.onStartCommand(start)
        assertEquals(Action.BOOT, plan.action)
        assertFalse(plan.restartedAfterCrash)
        assertEquals(2, l.boots)
        assertTrue(l.onDestroy())
    }

    @Test
    fun `unknown actions never boot`() {
        val l = ServiceLifecycle()
        assertEquals(Action.STOP_SELF, l.onStartCommand("com.evil.WHATEVER").action)
        l.onStartCommand(start)
        assertEquals(Action.IGNORE, l.onStartCommand("com.evil.WHATEVER").action)
        assertEquals(1, l.boots)
    }

    @Test
    fun `concurrent STARTs boot exactly once`() {
        val l = ServiceLifecycle()
        val pool = Executors.newFixedThreadPool(8)
        val boots = AtomicInteger()
        repeat(64) {
            pool.execute { if (l.onStartCommand(start).action == Action.BOOT) boots.incrementAndGet() }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, boots.get())
        assertEquals(1, l.boots)
    }

    // ------------------------------------------------------------------ StartConfig

    @Test
    fun `intent values win over saved settings`() {
        assertEquals(
            StartConfig("intent-token", "/sdcard/m.task"),
            StartConfig.resolve("intent-token", "/sdcard/m.task", "saved", "/saved.task", "build", "/default.task")
        )
    }

    @Test
    fun `null intent falls back to saved settings then build defaults`() {
        assertEquals(
            StartConfig("saved", "/saved.task"),
            StartConfig.resolve(null, null, "saved", "/saved.task", "build", "/default.task")
        )
        assertEquals(
            StartConfig("build", "/default.task"),
            StartConfig.resolve(null, null, null, null, "build", "/default.task")
        )
    }

    @Test
    fun `blank values fall through and are trimmed`() {
        assertEquals(
            StartConfig("saved", "/default.task"),
            StartConfig.resolve("", "  ", " saved ", "", "build", "/default.task")
        )
        assertEquals(
            StartConfig("", "/default.task"),
            StartConfig.resolve(null, null, "   ", null, "", "/default.task")
        )
    }
}
