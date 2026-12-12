package com.d6.jarvis

/**
 * Request checks for the loopback HTTP API ([HttpApiServer]), same contract as the gateways
 * (pixel-agent-v2 `server.py` / `main.rs`):
 *
 *  1. The Host header must name a loopback address (`127.0.0.1`, `localhost`, `[::1]`, any port,
 *     so `adb forward tcp:19090 tcp:9090` still works). A web page that rebinds its own DNS name
 *     to 127.0.0.1 sends its own name as Host and is refused (DNS rebinding).
 *  2. A request carrying an `Origin` header must be same-origin (`http://<Host>`), and
 *     `Sec-Fetch-Site`, when sent, must be `none` or `same-origin`. Browsers send these on every
 *     cross-site request, so a page you visit cannot drive inference or `/load-model` (CSRF).
 *     Command-line clients (curl, the gateways, OpenClaw) send neither and are unaffected.
 *  3. A POST with a body must be `Content-Type: application/json` (415): an HTML form or a
 *     "simple" `fetch` can only send form or text/plain bodies.
 *  4. Bodies are capped at [MAX_BODY_BYTES] (413), and a bad Content-Length is a 400, before
 *     any buffer is allocated.
 *
 * No CORS headers are ever sent, so browsers keep cross-origin responses unreadable.
 * Header names are lower-case, as NanoHTTPD delivers them.
 */
object ApiGuard {
    const val MAX_BODY_BYTES = 256 * 1024

    data class Rejection(val status: Int, val message: String)

    /** The body length a request declares, or why it is unacceptable. */
    sealed class BodyLength {
        data class Ok(val bytes: Int) : BodyLength()
        data class Bad(val rejection: Rejection) : BodyLength()
    }

    private val LOOPBACK_NAMES = setOf("127.0.0.1", "localhost", "[::1]")
    private val SAFE_FETCH_SITES = setOf("none", "same-origin")

    /** True for `127.0.0.1`, `localhost` or `[::1]`, with or without a numeric port. */
    fun isLoopbackHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase() ?: return false
        if (h.isEmpty()) return false
        val name: String
        val port: String?
        if (h.startsWith("[")) {
            val close = h.indexOf(']')
            if (close < 0) return false
            name = h.substring(0, close + 1)
            val rest = h.substring(close + 1)
            port = if (rest.isEmpty()) null else if (rest.startsWith(":")) rest.substring(1) else return false
        } else {
            val parts = h.split(':')
            if (parts.size > 2) return false
            name = parts[0]
            port = parts.getOrNull(1)
        }
        if (port != null && (port.isEmpty() || port.length > 5 || !port.all { it.isDigit() })) return false
        return name in LOOPBACK_NAMES
    }

    /** Host / Origin / Sec-Fetch-Site / Content-Type checks. Null means the request may proceed. */
    fun check(method: String, headers: Map<String, String>): Rejection? {
        val host = headers["host"]
        if (!isLoopbackHost(host)) return Rejection(403, "forbidden: Host header not allowed")

        headers["origin"]?.let { origin ->
            if (!origin.trim().equals("http://${host!!.trim()}", ignoreCase = true)) {
                return Rejection(403, "forbidden: cross-origin request")
            }
        }
        headers["sec-fetch-site"]?.let { site ->
            if (site.trim().lowercase() !in SAFE_FETCH_SITES) {
                return Rejection(403, "forbidden: cross-site request")
            }
        }

        if (method.equals("POST", ignoreCase = true) && hasBody(headers)) {
            val type = headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
            if (type != "application/json") return Rejection(415, "Content-Type must be application/json")
        }
        return null
    }

    /** True when the request declares a non-empty body (or a body of unknown length). */
    fun hasBody(headers: Map<String, String>): Boolean {
        if (headers.containsKey("transfer-encoding")) return true
        val raw = headers["content-length"]?.trim() ?: return false
        return raw != "0"
    }

    /** Validates Content-Length before anything is read or allocated. */
    fun bodyLength(headers: Map<String, String>, max: Int = MAX_BODY_BYTES): BodyLength {
        if (headers.containsKey("transfer-encoding")) {
            return BodyLength.Bad(Rejection(411, "Content-Length required"))
        }
        val raw = headers["content-length"]?.trim()
            ?: return BodyLength.Bad(Rejection(411, "Content-Length required"))
        val n = raw.toLongOrNull()
        if (n == null || n < 0 || !raw.all { it.isDigit() }) {
            return BodyLength.Bad(Rejection(400, "Invalid Content-Length"))
        }
        if (n > max) return BodyLength.Bad(Rejection(413, "Request body too large (max $max bytes)"))
        return BodyLength.Ok(n.toInt())
    }
}
