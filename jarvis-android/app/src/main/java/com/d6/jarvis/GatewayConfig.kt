package com.d6.jarvis

/**
 * Where the gateway lives and how to authenticate to it. Pure Kotlin (no Android imports) so
 * it is unit-tested on the JVM: see app/src/test/.../GatewayConfigTest.kt.
 *
 * Default target is the pixel-agent-v2 Python gateway (`server.py`), which listens on
 * 127.0.0.1:18790. The OpenClaw / clawdbot gateway and the Rust gateway use 18789: enter
 * `18789` (or the full URL) in the app's GATEWAY URL field to use one of those instead.
 *
 * The gateway token is the bearer token from Termux: `cat ~/.config/pixel-gateway/token`
 * (or GATEWAY_TOKEN). The app cannot read Termux's files, so it is pasted into the app once
 * and kept in the app's private SharedPreferences. Blank falls back to the build-time
 * `jarvis.gatewayApiKey` from local.properties, then to no token (gateway auth off).
 */
object GatewayConfig {
    const val DEFAULT_PORT = 18790
    const val DEFAULT_URL = "http://127.0.0.1:$DEFAULT_PORT"

    // SharedPreferences shared by MainActivity, JarvisService and BootReceiver.
    const val PREFS = "jarvis_prefs"
    const val PREF_GATEWAY_URL = "gateway_url"
    const val PREF_GATEWAY_TOKEN = "gateway_token"

    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "[::1]")
    private val HOST_PORT = Regex("""^(\[[0-9A-Fa-f:.]+]|[A-Za-z0-9.-]+)(?::(\d{1,5}))?$""")

    /**
     * Normalize what the user typed into a base URL, or null if it is not acceptable.
     *
     * Accepts a bare port ("18789"), "host:port", or "http://host:port[/]". Only loopback
     * hosts are allowed: the token travels in cleartext HTTP, and network_security_config.xml
     * only permits cleartext to 127.0.0.1 / localhost anyway. Blank means the default.
     */
    fun normalizeUrl(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return DEFAULT_URL
        if (s.all { it.isDigit() }) {
            val port = s.toIntOrNull() ?: return null
            return if (port in 1..65535) "http://127.0.0.1:$port" else null
        }
        val rest = when {
            s.startsWith("http://", ignoreCase = true) -> s.substring(7)
            s.contains("://") -> return null // https or anything else: not a loopback gateway
            else -> s
        }.trimEnd('/')
        if (rest.contains('/') || rest.contains('@') || rest.contains('?') || rest.contains('#')) {
            return null
        }
        val m = HOST_PORT.matchEntire(rest) ?: return null
        val host = m.groupValues[1].lowercase()
        if (host !in LOOPBACK_HOSTS) return null
        val port = if (m.groupValues[2].isEmpty()) DEFAULT_PORT else m.groupValues[2].toInt()
        if (port !in 1..65535) return null
        return "http://$host:$port"
    }

    /** Entered token wins; blank falls back to the build-time key; blank both = no token. */
    fun resolveToken(entered: String?, buildDefault: String?): String? {
        val t = entered?.trim().orEmpty()
        if (t.isNotEmpty()) return t
        val d = buildDefault?.trim().orEmpty()
        return d.ifEmpty { null }
    }

    /**
     * A token is usable as an HTTP header value only if it is visible ASCII. OkHttp throws
     * IllegalArgumentException on anything else (e.g. a newline pasted mid-token), which
     * would crash the request path instead of reporting a bad token.
     */
    fun isValidToken(token: String): Boolean =
        token.isNotEmpty() && token.all { it in '!'..'~' }

    /** The Authorization header value, or null when there is no (valid) token. */
    fun authorizationHeader(token: String?): String? =
        token?.takeIf { isValidToken(it) }?.let { "Bearer $it" }

    /** Human-readable explanation for a gateway HTTP error status. */
    fun describeHttpError(code: Int, message: String): String = when (code) {
        401 -> "HTTP 401: gateway rejected the credentials (token). Paste the output of " +
            "`cat ~/.config/pixel-gateway/token` (Termux) into GATEWAY TOKEN and restart Jarvis."
        403 -> "HTTP 403: gateway refused the request (Host/Origin check). Use a 127.0.0.1 URL."
        else -> "HTTP $code: $message"
    }
}
