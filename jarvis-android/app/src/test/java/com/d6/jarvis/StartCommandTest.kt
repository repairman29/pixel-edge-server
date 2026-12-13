package com.d6.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartCommandTest {

    private fun resolve(
        action: String? = StartCommand.ACTION_START,
        intentPresent: Boolean = true,
        extraToken: String? = null,
        extraModelPath: String? = null,
        savedToken: String? = null,
        savedModelPath: String? = null,
        buildToken: String = "build-token"
    ) = StartCommand.resolve(
        action, intentPresent, extraToken, extraModelPath, savedToken, savedModelPath,
        buildToken, defaultModelPath = "/default/model.task"
    )

    @Test
    fun `explicit start uses the intent's settings`() {
        assertEquals(
            StartCommand.Start("tg", "/sdcard/m.task", restartedBySystem = false),
            resolve(extraToken = "tg", extraModelPath = "/sdcard/m.task", savedToken = "old", savedModelPath = "/old")
        )
    }

    @Test
    fun `explicit start falls back to the build token and default model`() {
        assertEquals(
            StartCommand.Start("build-token", "/default/model.task", restartedBySystem = false),
            resolve(extraToken = "", extraModelPath = "  ")
        )
    }

    @Test
    fun `sticky restart with a null intent boots from the saved settings`() {
        assertEquals(
            StartCommand.Start("saved", "/sdcard/m.task", restartedBySystem = true),
            resolve(action = null, intentPresent = false, savedToken = "saved", savedModelPath = "/sdcard/m.task")
        )
        // Nothing saved yet: still boots (HTTP API at least) with the build defaults.
        assertEquals(
            StartCommand.Start("build-token", "/default/model.task", restartedBySystem = true),
            resolve(action = null, intentPresent = false, savedToken = " ", savedModelPath = "")
        )
    }

    @Test
    fun `stop and unknown actions`() {
        assertEquals(StartCommand.Stop, resolve(action = StartCommand.ACTION_STOP))
        assertEquals(StartCommand.Ignore, resolve(action = "com.example.OTHER"))
        // An intent without an action is not a system restart.
        assertEquals(StartCommand.Ignore, resolve(action = null, intentPresent = true))
    }

    @Test
    fun `auto start on boot and app update unless the user stopped the service`() {
        val boot = "android.intent.action.BOOT_COMPLETED"
        val update = "android.intent.action.MY_PACKAGE_REPLACED"
        assertTrue(StartCommand.shouldAutoStart(boot, null))   // older installs: no pref yet
        assertTrue(StartCommand.shouldAutoStart(boot, true))
        assertTrue(StartCommand.shouldAutoStart(update, true))
        assertFalse(StartCommand.shouldAutoStart(boot, false))
        assertFalse(StartCommand.shouldAutoStart(update, false))
        assertFalse(StartCommand.shouldAutoStart("android.intent.action.SCREEN_ON", true))
        assertFalse(StartCommand.shouldAutoStart(null, true))
    }
}
