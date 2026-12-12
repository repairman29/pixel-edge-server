package com.d6.jarvis

import com.d6.jarvis.BackendRouter.Backend
import org.junit.Assert.assertEquals
import org.junit.Test

class BackendRouterTest {

    @Test
    fun `routing table`() {
        // preferGateway, gatewayUp, localReady -> backend
        val cases = listOf(
            Triple(true, true, true) to Backend.GATEWAY,
            Triple(true, true, false) to Backend.GATEWAY,
            Triple(true, false, true) to Backend.LOCAL,   // offline fallback
            Triple(true, false, false) to Backend.NONE,
            Triple(false, true, true) to Backend.LOCAL,
            Triple(false, true, false) to Backend.GATEWAY, // local not loaded yet
            Triple(false, false, true) to Backend.LOCAL,
            Triple(false, false, false) to Backend.NONE
        )
        for ((input, expected) in cases) {
            assertEquals(input.toString(), expected, BackendRouter.choose(input.first, input.second, input.third))
        }
    }
}
