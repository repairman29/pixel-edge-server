package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Clients that hang up while their request waits for, or runs on, the local model: the request
 * thread and its connection slot must be freed, and a request still queued must never start a
 * generation for nobody.
 */
class ClientDisconnectTest {

    private val body = """{"messages":[{"role":"user","content":"hi"}]}"""

    /** Sends a chat request on a raw socket and returns it still open (caller closes = hang up). */
    private fun send(port: Int): Socket = Socket("127.0.0.1", port).also { s ->
        val req = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
        s.getOutputStream().apply { write(req.toByteArray()); flush() }
    }

    private fun waitUntil(ms: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a request abandoned while queued never generates`() {
        val model = slotModel(queueMs = 10_000, genMs = 10_000, workMs = 800)
        JarvisUnderTest(model = model).use { j ->
            val first = send(j.port)
            waitUntil(2_000, "first generation started") { model.started.get() == 1 }
            val second = send(j.port)
            Thread.sleep(100)
            second.close() // hangs up while queued behind the first
            val reply = first.getInputStream().bufferedReader().readLine()
            assertTrue(reply, reply.startsWith("HTTP/1.1 200"))
            first.close()
            Thread.sleep(1_500)
            assertEquals("a generation ran for a client that had hung up", 1, model.started.get())
            assertEquals(0, j.connections.active)
        }
    }

    @Test
    fun `hanging up mid-generation frees the request thread at once`() {
        val model = slotModel(queueMs = 10_000, genMs = 10_000, workMs = 3_000)
        JarvisUnderTest(model = model).use { j ->
            val c = send(j.port)
            waitUntil(2_000, "generation started") { model.started.get() == 1 }
            c.close()
            // The native generation cannot be interrupted and keeps the model until it ends, but
            // the HTTP thread and its connection slot must not wait for it.
            waitUntil(1_500, "connection slot freed") { j.connections.active == 0 }
            assertEquals(1, model.running.get())
            waitUntil(5_000, "generation finished") { model.running.get() == 0 }
            assertTrue(!model.slot.isBusy)
        }
    }

    @Test
    fun `clients that stay connected are never mistaken for gone`() {
        val model = slotModel(queueMs = 10_000, genMs = 10_000, workMs = 700)
        JarvisUnderTest(model = model).use { j ->
            val pool = Executors.newFixedThreadPool(3)
            try {
                // Three patient clients: two wait ~0.7 s and ~1.4 s in the queue, polled 7-14 times.
                val results = pool.invokeAll(List(3) { Callable { httpPost("${j.url}/v1/chat/completions", body) } })
                assertEquals(listOf(200, 200, 200), results.map { it.get().status })
            } finally {
                pool.shutdownNow()
            }
            assertEquals(3, model.completed.get())
            // Kept-alive connections still work afterwards (the watch consumed nothing).
            assertEquals(200, httpPost("${j.url}/v1/chat/completions", body).status)
            assertEquals(200, httpGet("${j.url}/health").status)
        }
    }

    @Test
    fun `pipelined bytes seen by the watch close the connection after the reply`() {
        val model = slotModel(queueMs = 10_000, genMs = 10_000, workMs = 400)
        JarvisUnderTest(model = model).use { j ->
            Socket("127.0.0.1", j.port).use { s ->
                s.soTimeout = 5_000
                val req = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:${j.port}\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
                // The next request arrives while the first is generating.
                s.getOutputStream().apply { write(req.toByteArray()); flush() }
                Thread.sleep(150)
                s.getOutputStream().apply { write("GET /health HTTP/1.1\r\nHost: 127.0.0.1:${j.port}\r\n\r\n".toByteArray()); flush() }
                val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue(text, text.startsWith("HTTP/1.1 200"))
                assertTrue(text, text.contains("Connection: close", ignoreCase = true))
                // The half-eaten second request was not answered as garbage.
                assertTrue(text, !text.contains("HTTP/1.1 400"))
            }
        }
    }

    @Test
    fun `soak - random hang-ups never leak threads or wedge the model`() {
        val model = slotModel(queueMs = 3_000, genMs = 5_000, workMs = 25)
        val rnd = Random(20261213)
        val plans = List(240) { rnd.nextInt(4) } // 0: patient; 1-3: hang up after 0-300 ms
        val delays = List(240) { rnd.nextInt(300).toLong() }
        val baseline = threads()
        JarvisUnderTest(model = model, maxConnections = 8).use { j ->
            val pool = Executors.newFixedThreadPool(12)
            try {
                val results = pool.invokeAll(plans.indices.map { i ->
                    Callable {
                        if (plans[i] == 0) {
                            try {
                                httpPost("${j.url}/v1/chat/completions", body).status
                            } catch (e: java.io.IOException) {
                                -1 // refused at the connection cap
                            }
                        } else {
                            try {
                                send(j.port).use { Thread.sleep(delays[i]) }
                            } catch (e: java.io.IOException) {
                            }
                            0
                        }
                    }
                }, 120, TimeUnit.SECONDS).map { it.get() }
                val patient = results.filterIndexed { i, _ -> plans[i] == 0 }
                // Patient clients get an answer or a clean busy / cap refusal, never a 500 or a hang.
                assertTrue(patient.toString(), patient.all { it == 200 || it == 503 || it == -1 })
                assertTrue(patient.toString(), patient.count { it == 200 } > patient.size / 2)
            } finally {
                pool.shutdownNow()
            }
            waitUntil(10_000, "all connections released") { j.connections.active == 0 }
            waitUntil(10_000, "model idle") { !model.slot.isBusy }
            assertEquals(1, model.maxRunning.get())
            assertEquals("every generation that started finished", model.started.get(), model.completed.get())
            // Nothing wedged: a fresh request is served at once.
            val started = System.nanoTime()
            assertEquals(200, httpPost("${j.url}/v1/chat/completions", body).status)
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2))
        }
        waitUntil(10_000, "request threads exited") { threads() <= baseline }
    }

    private fun threads() = Thread.getAllStackTraces().keys.count {
        it.isAlive && it.name.startsWith(BoundedAsyncRunner.THREAD_PREFIX)
    }
}
