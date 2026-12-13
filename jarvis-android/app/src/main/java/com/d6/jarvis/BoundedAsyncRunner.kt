package com.d6.jarvis

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * NanoHTTPD connection runner with a cap, replacing its DefaultAsyncRunner.
 *
 * The default starts a new thread for every accepted connection, with no limit. Any app on the
 * phone can reach 127.0.0.1:9090, so a few thousand idle connections meant a few thousand
 * threads (each with its own stack) until thread creation failed with an OutOfMemoryError,
 * which takes the whole Jarvis process down. Here at most [maxConnections] are served at once;
 * a connection over the cap is closed straight away (the client sees a reset and can retry),
 * and idle ones still time out after NanoHTTPD's socket read timeout.
 *
 * Request threads also get an uncaught-exception handler: an Error thrown while handling one
 * request (a StackOverflowError from a hostile payload, say) closes that connection and is
 * logged, instead of reaching Android's default handler, which kills the process.
 */
class BoundedAsyncRunner(val maxConnections: Int = DEFAULT_MAX_CONNECTIONS) : NanoHTTPD.AsyncRunner {

    companion object {
        private const val TAG = "HttpApiServer"
        /** Jarvis serves the local gateways and a few tools; one model slot does the real work. */
        const val DEFAULT_MAX_CONNECTIONS = 16
        const val THREAD_PREFIX = "Jarvis HTTP #"
    }

    init {
        require(maxConnections > 0) { "maxConnections must be positive" }
    }

    private val running = Collections.synchronizedList(mutableListOf<NanoHTTPD.ClientHandler>())
    private val count = AtomicLong()

    /** Connections refused because the cap was reached (diagnostics / tests). */
    val rejected = AtomicLong()

    val active: Int get() = running.size

    override fun exec(handler: NanoHTTPD.ClientHandler) {
        val admitted = synchronized(running) {
            if (running.size >= maxConnections) false else running.add(handler)
        }
        if (!admitted) {
            rejected.incrementAndGet()
            handler.close()
            return
        }
        val t = Thread(handler, THREAD_PREFIX + count.incrementAndGet())
        t.isDaemon = true
        t.setUncaughtExceptionHandler { _, e ->
            Log.e(TAG, "request thread died: $e")
            closed(handler)
            handler.close()
        }
        try {
            t.start()
        } catch (e: Throwable) {
            // e.g. OutOfMemoryError "pthread_create failed": refuse this one connection only.
            Log.e(TAG, "could not start a request thread: $e")
            closed(handler)
            handler.close()
        }
    }

    override fun closed(handler: NanoHTTPD.ClientHandler) {
        running.remove(handler)
    }

    override fun closeAll() {
        val all = synchronized(running) { running.toList().also { running.clear() } }
        all.forEach { it.close() }
    }
}
