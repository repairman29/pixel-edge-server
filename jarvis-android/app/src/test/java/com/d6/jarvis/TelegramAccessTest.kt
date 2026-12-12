package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramAccessTest {

    @Test
    fun `parses comma and whitespace separated ids and drops junk`() {
        assertEquals(setOf(1L, 22L, 333L), TelegramAccess.parse(" 1, 22 333,abc,,").allowedUserIds)
        assertFalse(TelegramAccess.parse("").isConfigured)
        assertFalse(TelegramAccess.parse(null).isConfigured)
    }

    @Test
    fun `no allowlist - chat open, device control closed`() {
        val a = TelegramAccess.parse("")
        assertTrue(a.mayChat(42))
        assertTrue(a.mayChat(null))
        assertFalse(a.mayControlDevice(42))
        assertFalse(a.mayControlDevice(null))
    }

    @Test
    fun `allowlist - strangers ignored, members trusted`() {
        val a = TelegramAccess.parse("42")
        assertTrue(a.mayChat(42))
        assertTrue(a.mayControlDevice(42))
        assertFalse(a.mayChat(7))
        assertFalse(a.mayControlDevice(7))
        assertFalse(a.mayChat(null))
    }

    @Test
    fun `privileged commands are recognised`() {
        listOf("!shell ls", "!exec /x.sh", "!python 1", "!write a | b", "!read /f", "!ls /",
            "!find x", "!ping h", "!system", "!use local", "  !SHELL id", "!shell\nid").forEach {
            assertTrue(it, TelegramAccess.isPrivileged(it))
        }
        listOf("hello", "/status", "/gateway", "!shellfish", "tell me about !shell").forEach {
            assertFalse(it, TelegramAccess.isPrivileged(it))
        }
    }
}
