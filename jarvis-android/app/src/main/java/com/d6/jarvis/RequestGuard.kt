package com.d6.jarvis

/**
 * Browser-hardening checks for the unauthenticated local API on 127.0.0.1:9090 (same contract
 * as the Python and Rust gateways). Binding to loopback keeps the network out, but not a web
 * page in a browser on the phone (or on a computer with `adb forward`):
 *
 *  - **DNS rebinding:** a page on attacker.example re-resolves its own name to 127.0.0.1 and can
 *    then read responses (/health: battery, network, Telegram state; inference output). The
 *    Host header still says attacker.example, so only loopback names are accepted
 *    (127.0.0.1, localhost, [::1], any port, so `adb forward tcp:N tcp:9090` keeps working).
 *  - **Cross-site requests:** a page can fire requests it cannot read. `<img src=…/load-model>`
 *    would start a model load (minutes of heat and battery); a form POST would run inference.
 *    Browsers mark those with `Sec-Fetch-Site: cross-site` / `same-site` and with an Origin on
 *    POST, so both are refused. Non-browser clients (curl, the gateways, OkHttp) send neither.
 *  - **Simple POSTs:** a request body must be `application/json`, which a page can't send
 *    cross-origin without a CORS preflight (and no CORS headers are ever sent).
 *  - **Body size:** Content-Length is required (411) and capped before anything is allocated.
 *
 * Header names are lower-case (NanoHTTPD's map).
 */
object RequestGuard {

    const val MAX_BODY_BYTES = 1024 * 1024

    data class Rejection(val status: Int, val message: String)

    private val LOOPBACK_NAMES = setOf("127.0.0.1", "localhost", "[::1]")

    /** True for a loopback Host header value, with or without a port. */
    fun isLoopbackHost(raw: String?): Boolean {
        val host = raw?.trim()?.lowercase() ?: return false
        if (host.isEmpty()) return false
        val name = if (host.startsWith("[")) {
            val end = host.indexOf(']')
            if (end < 0) return false
            val rest = host.substring(end + 1)
            if (rest.isNotEmpty() && !isPortSuffix(rest)) return false
            host.substring(0, end + 1)
        } else {
            val colon = host.indexOf(':')
            if (colon >= 0 && !isPortSuffix(host.substring(colon))) return false
            if (colon >= 0) host.substring(0, colon) else host
        }
        return name in LOOPBACK_NAMES
    }

    private fun isPortSuffix(s: String): Boolean =
        s.length in 2..6 && s[0] == ':' && s.substring(1).all { it in '0'..'9' }

    /**
     * @param method HTTP method, upper-case
     * @param headers lower-case header names
     * @param hasBody whether this route reads a JSON body (Content-Type is enforced only then)
     * @return null when the request may proceed
     */
    fun check(method: String, headers: Map<String, String>, hasBody: Boolean): Rejection? {
        val host = headers["host"]
        if (!isLoopbackHost(host)) return Rejection(403, "forbidden: Host header not allowed")

        val fetchSite = headers["sec-fetch-site"]?.trim()?.lowercase()
        if (fetchSite != null && fetchSite != "same-origin" && fetchSite != "none") {
            return Rejection(403, "forbidden: cross-site request")
        }

        val origin = headers["origin"]?.trim()?.lowercase()
        if (origin != null && origin != "http://${host!!.trim().lowercase()}") {
            return Rejection(403, "forbidden: cross-origin request")
        }

        if (method == "POST" && hasBody) {
            val length = headers["content-length"]?.trim()
            val declared = length?.toLongOrNull()
            if (length == null) {
                // NanoHTTPD does not decode chunked bodies: without a length the body was read as
                // nothing, and its bytes were then parsed as the next request on the connection.
                return Rejection(411, "Content-Length required (chunked bodies are not supported)")
            }
            if (declared == null || declared < 0) {
                return Rejection(400, "invalid Content-Length")
            }
            if (declared > MAX_BODY_BYTES) {
                return Rejection(413, "body larger than $MAX_BODY_BYTES bytes")
            }
            if (declared > 0) {
                val type = headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
                if (type != "application/json") {
                    return Rejection(415, "Content-Type must be application/json")
                }
            }
        }
        return null
    }
}
