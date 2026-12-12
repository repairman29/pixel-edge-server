package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayConfigTest {

    @Test
    fun defaultTargetsPythonGatewayPort() {
        // Regression: the app was hardcoded to 18789 while server.py listens on 18790.
        assertEquals("http://127.0.0.1:18790", GatewayConfig.DEFAULT_URL)
        assertEquals(GatewayConfig.DEFAULT_URL, GatewayConfig.normalizeUrl(null))
        assertEquals(GatewayConfig.DEFAULT_URL, GatewayConfig.normalizeUrl("   "))
    }

    @Test
    fun acceptsLoopbackForms() {
        assertEquals("http://127.0.0.1:18789", GatewayConfig.normalizeUrl("18789"))
        assertEquals("http://127.0.0.1:18789", GatewayConfig.normalizeUrl(" http://127.0.0.1:18789/ "))
        assertEquals("http://127.0.0.1:18789", GatewayConfig.normalizeUrl("HTTP://127.0.0.1:18789"))
        assertEquals("http://localhost:18790", GatewayConfig.normalizeUrl("LOCALHOST:18790"))
        assertEquals("http://[::1]:18790", GatewayConfig.normalizeUrl("http://[::1]:18790"))
        assertEquals("http://127.0.0.1:18790", GatewayConfig.normalizeUrl("127.0.0.1"))
    }

    @Test
    fun rejectsNonLoopbackAndMalformed() {
        for (bad in listOf(
            "http://192.168.1.5:18790",
            "http://evil.example:18790",
            "https://127.0.0.1:18790",
            "ftp://127.0.0.1",
            "http://127.0.0.1:18790/v1",
            "http://user@127.0.0.1:18790",
            "http://127.0.0.1.evil.example:18790",
            "127.0.0.1:99999",
            "0",
            "70000",
            "http://127.0.0.1:abc",
        )) {
            assertNull(bad, GatewayConfig.normalizeUrl(bad))
        }
    }

    @Test
    fun tokenResolution() {
        assertEquals("abc", GatewayConfig.resolveToken("  abc\n", "build"))
        assertEquals("build", GatewayConfig.resolveToken("", " build "))
        assertEquals("build", GatewayConfig.resolveToken(null, "build"))
        assertNull(GatewayConfig.resolveToken("  ", ""))
        assertNull(GatewayConfig.resolveToken(null, null))
    }

    @Test
    fun authorizationHeader() {
        assertEquals("Bearer s3cr3t+/=", GatewayConfig.authorizationHeader("s3cr3t+/="))
        assertNull(GatewayConfig.authorizationHeader(null))
        assertNull(GatewayConfig.authorizationHeader(""))
        // Control characters would make OkHttp throw; treat as no usable token.
        assertNull(GatewayConfig.authorizationHeader("abc\ndef"))
        assertNull(GatewayConfig.authorizationHeader("abc def"))
        assertNull(GatewayConfig.authorizationHeader("tökén"))
        assertTrue(GatewayConfig.isValidToken("A-z_0.9~"))
        assertFalse(GatewayConfig.isValidToken("a\tb"))
    }

    @Test
    fun describesAuthFailures() {
        assertTrue(GatewayConfig.describeHttpError(401, "Unauthorized").contains("pixel-gateway/token"))
        assertTrue(GatewayConfig.describeHttpError(403, "Forbidden").startsWith("HTTP 403"))
        assertEquals("HTTP 500: boom", GatewayConfig.describeHttpError(500, "boom"))
    }
}
