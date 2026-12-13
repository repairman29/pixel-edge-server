package com.d6.jarvis

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException

/** The HTTP client hung up while its request was waiting for, or running on, the local model. */
class ClientGoneException : CancellationException("client disconnected")

/**
 * Tells whether the client on [socket] has gone, without disturbing the request.
 *
 * Called only from the request thread while it waits on the model, when nothing else reads
 * the socket: a read with a 1 ms timeout returns -1 once the peer has closed (FIN) and throws
 * on a reset. No data means the client is still waiting. If the client did send bytes (a
 * pipelined next request, which none of Jarvis's clients do), they have been consumed, so
 * [consumedInput] is set and the response must close the connection.
 *
 * A client that half-closes (shuts down its output and still waits for the reply) looks gone.
 * curl, OkHttp, urllib and reqwest don't do that.
 */
class ClientWatch(private val socket: Socket) {

    @Volatile var consumedInput = false
        private set

    @Volatile var gone = false
        private set

    fun isGone(): Boolean {
        if (gone) return true
        if (consumedInput || socket.isClosed) return socket.isClosed.also { gone = it }
        val previous = try {
            socket.soTimeout
        } catch (e: IOException) {
            return true.also { gone = true }
        }
        return try {
            socket.soTimeout = 1
            when (socket.getInputStream().read()) {
                -1 -> true.also { gone = true }
                else -> {
                    consumedInput = true
                    false
                }
            }
        } catch (e: SocketTimeoutException) {
            false
        } catch (e: IOException) {
            true.also { gone = true }
        } finally {
            try {
                if (!socket.isClosed) socket.soTimeout = previous
            } catch (_: IOException) {
            }
        }
    }
}
