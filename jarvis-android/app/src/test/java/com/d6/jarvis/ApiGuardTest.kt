package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiGuardTest {

    private fun h(vararg pairs: Pair<String, String>) = mapOf(*pairs)
    private val local = "host" to "127.0.0.1:9090"
    private val json = "content-type" to "application/json"

    @Test
    fun `loopback hosts are accepted with or without a port`() {
        for (host in listOf(
            "127.0.0.1", "127.0.0.1:9090", "localhost", "localhost:19090", "LOCALHOST:9090",
            "[::1]", "[::1]:9090", " 127.0.0.1:9090 "
        )) {
            assertTrue(host, ApiGuard.isLoopbackHost(host))
        }
    }

    @Test
    fun `non-loopback and malformed hosts are refused`() {
        for (host in listOf(
            null, "", "evil.example", "evil.example:9090", "127.0.0.1.evil.example", "localhost.evil.example",
            "192.168.1.20:9090", "0.0.0.0:9090", "127.0.0.2", "::1", "[::1", "[::1]x", "[::1]:",
            "127.0.0.1:", "127.0.0.1:90a", "127.0.0.1:123456", "127.0.0.1:9090:1", "user@127.0.0.1"
        )) {
            assertFalse("$host", ApiGuard.isLoopbackHost(host))
        }
    }

    @Test
    fun `missing or foreign Host is 403 (DNS rebinding)`() {
        assertEquals(403, ApiGuard.check("GET", h())!!.status)
        assertEquals(403, ApiGuard.check("GET", h("host" to "attacker.example:9090"))!!.status)
        assertNull(ApiGuard.check("GET", h(local)))
    }

    @Test
    fun `same-origin Origin is allowed and cross-origin is 403`() {
        assertNull(ApiGuard.check("GET", h(local, "origin" to "http://127.0.0.1:9090")))
        assertNull(ApiGuard.check("GET", h("host" to "localhost:9090", "origin" to "http://LOCALHOST:9090")))
        for (origin in listOf(
            "https://evil.example", "null", "http://127.0.0.1:9091", "http://localhost:9090", "https://127.0.0.1:9090", ""
        )) {
            val r = ApiGuard.check("GET", h(local, "origin" to origin))
            assertEquals(origin, 403, r?.status)
        }
    }

    @Test
    fun `cross-site Sec-Fetch-Site is 403 even without Origin`() {
        assertNull(ApiGuard.check("GET", h(local, "sec-fetch-site" to "none")))
        assertNull(ApiGuard.check("GET", h(local, "sec-fetch-site" to "same-origin")))
        assertEquals(403, ApiGuard.check("GET", h(local, "sec-fetch-site" to "cross-site"))!!.status)
        assertEquals(403, ApiGuard.check("GET", h(local, "sec-fetch-site" to "same-site"))!!.status)
    }

    @Test
    fun `POST bodies must be JSON`() {
        val len = "content-length" to "12"
        assertNull(ApiGuard.check("POST", h(local, len, json)))
        assertNull(ApiGuard.check("POST", h(local, len, "content-type" to "Application/JSON; charset=utf-8")))
        for (type in listOf("text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x")) {
            assertEquals(type, 415, ApiGuard.check("POST", h(local, len, "content-type" to type))?.status)
        }
        assertEquals(415, ApiGuard.check("POST", h(local, len))!!.status)
        assertEquals(415, ApiGuard.check("POST", h(local, "transfer-encoding" to "chunked"))!!.status)
    }

    @Test
    fun `an empty POST needs no content type (curl -X POST load-model)`() {
        assertNull(ApiGuard.check("POST", h(local)))
        assertNull(ApiGuard.check("POST", h(local, "content-length" to "0")))
    }

    @Test
    fun `Host is checked before Origin and content type`() {
        val r = ApiGuard.check("POST", h("host" to "evil.example", "content-length" to "3", "content-type" to "text/plain"))
        assertEquals(403, r!!.status)
        assertTrue(r.message.contains("Host"))
    }

    @Test
    fun `body length is validated before allocation`() {
        assertEquals(ApiGuard.BodyLength.Ok(12), ApiGuard.bodyLength(h("content-length" to "12")))
        assertEquals(ApiGuard.BodyLength.Ok(0), ApiGuard.bodyLength(h("content-length" to "0")))
        assertEquals(
            ApiGuard.BodyLength.Ok(ApiGuard.MAX_BODY_BYTES),
            ApiGuard.bodyLength(h("content-length" to ApiGuard.MAX_BODY_BYTES.toString()))
        )
        fun status(v: String) = (ApiGuard.bodyLength(h("content-length" to v)) as ApiGuard.BodyLength.Bad).rejection.status
        assertEquals(413, status((ApiGuard.MAX_BODY_BYTES + 1).toString()))
        assertEquals(413, status("99999999999"))
        assertEquals(400, status("-1"))
        assertEquals(400, status("+5"))
        assertEquals(400, status("abc"))
        assertEquals(400, status(""))
        assertEquals(400, status("1e3"))
        assertEquals(400, status("99999999999999999999999"))
        assertEquals(
            411,
            (ApiGuard.bodyLength(h()) as ApiGuard.BodyLength.Bad).rejection.status
        )
        assertEquals(
            411,
            (ApiGuard.bodyLength(h("transfer-encoding" to "chunked")) as ApiGuard.BodyLength.Bad).rejection.status
        )
    }

    @Test
    fun `custom body cap`() {
        assertTrue(ApiGuard.bodyLength(h("content-length" to "11"), max = 10) is ApiGuard.BodyLength.Bad)
        assertEquals(ApiGuard.BodyLength.Ok(10), ApiGuard.bodyLength(h("content-length" to "10"), max = 10))
    }
}
