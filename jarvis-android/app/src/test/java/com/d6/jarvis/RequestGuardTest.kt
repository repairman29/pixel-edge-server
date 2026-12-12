package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestGuardTest {

    private fun h(vararg pairs: Pair<String, String>) = mapOf("host" to "127.0.0.1:9090") + pairs.toMap()

    private fun json(len: Int = 20, vararg extra: Pair<String, String>) =
        h("content-type" to "application/json", "content-length" to "$len", *extra)

    @Test
    fun `loopback host names with any port pass`() {
        for (host in listOf("127.0.0.1:9090", "localhost:9090", "LOCALHOST:19090", "[::1]:9090", "localhost", "127.0.0.1", "[::1]")) {
            assertTrue(host, RequestGuard.isLoopbackHost(host))
        }
    }

    @Test
    fun `rebinding and malformed hosts are refused`() {
        for (host in listOf(
            null, "", "attacker.example:9090", "127.0.0.1.attacker.example:9090", "localhost.:9090",
            "127.0.0.2:9090", "0.0.0.0:9090", "192.168.1.5:9090", "[::1", "[::1]x", "[::1]:", "localhost:90a",
            "localhost:9090:1", "[::ffff:127.0.0.1]:9090", "localhost:1234567"
        )) {
            assertFalse("$host", RequestGuard.isLoopbackHost(host))
        }
        val r = RequestGuard.check("GET", mapOf("host" to "evil.example:9090"), hasBody = false)
        assertEquals(403, r!!.status)
        assertTrue(r.message.contains("Host"))
        assertEquals(403, RequestGuard.check("GET", emptyMap(), hasBody = false)!!.status)
    }

    @Test
    fun `plain clients pass`() {
        assertNull(RequestGuard.check("GET", h(), hasBody = false))                 // curl /health
        assertNull(RequestGuard.check("POST", h(), hasBody = false))                // curl -X POST /load-model
        assertNull(RequestGuard.check("POST", json(), hasBody = true))              // gateways, OpenAI clients
        assertNull(RequestGuard.check("POST", json(20, "content-type" to "application/json; charset=utf-8"), hasBody = true))
        assertNull(RequestGuard.check("GET", h("sec-fetch-site" to "none"), hasBody = false))  // typed in the URL bar
        assertNull(RequestGuard.check("GET", h("origin" to "http://127.0.0.1:9090"), hasBody = false))
    }

    @Test
    fun `cross-site browser requests are refused, including GET load-model`() {
        for (site in listOf("cross-site", "same-site", "CROSS-SITE")) {
            val r = RequestGuard.check("GET", h("sec-fetch-site" to site), hasBody = false)
            assertEquals(site, 403, r!!.status)
        }
        assertNull(RequestGuard.check("GET", h("sec-fetch-site" to "same-origin"), hasBody = false))
    }

    @Test
    fun `foreign origins are refused`() {
        for (origin in listOf("http://evil.example", "null", "https://127.0.0.1:9090", "http://localhost:9090")) {
            val r = RequestGuard.check("POST", json(20, "origin" to origin), hasBody = true)
            assertEquals(origin, 403, r!!.status)
            assertTrue(r.message.contains("cross-origin"))
        }
    }

    @Test
    fun `bodies must be json`() {
        for (type in listOf(null, "text/plain", "application/x-www-form-urlencoded", "multipart/form-data")) {
            val headers = h("content-length" to "12") + (if (type != null) mapOf("content-type" to type) else emptyMap())
            assertEquals("$type", 415, RequestGuard.check("POST", headers, hasBody = true)!!.status)
        }
        // An empty body isn't a simple-POST vector; the route then answers 400 itself.
        assertNull(RequestGuard.check("POST", h("content-length" to "0"), hasBody = true))
    }

    @Test
    fun `body size and content-length are checked before allocation`() {
        assertNull(RequestGuard.check("POST", json(RequestGuard.MAX_BODY_BYTES), hasBody = true))
        assertEquals(413, RequestGuard.check("POST", json(RequestGuard.MAX_BODY_BYTES + 1), hasBody = true)!!.status)
        assertEquals(413, RequestGuard.check("POST", json().plus("content-length" to "99999999999"), hasBody = true)!!.status)
        assertEquals(400, RequestGuard.check("POST", json().plus("content-length" to "-1"), hasBody = true)!!.status)
        assertEquals(400, RequestGuard.check("POST", json().plus("content-length" to "ten"), hasBody = true)!!.status)
    }
}
