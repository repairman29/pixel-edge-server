package com.d6.jarvis

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts JarvisService after a reboot and after an app update (MY_PACKAGE_REPLACED: an update
 * kills the running service, and before this it stayed down until the next reboot). Stays quiet
 * when the user stopped the service ([StartCommand.PREF_SERVICE_ENABLED] = false). Both
 * broadcasts are exempt from Android 12's background foreground-service start limits.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences(GatewayConfig.PREFS, Context.MODE_PRIVATE)
        val enabled = if (prefs.contains(StartCommand.PREF_SERVICE_ENABLED)) {
            prefs.getBoolean(StartCommand.PREF_SERVICE_ENABLED, true)
        } else {
            null
        }
        if (!StartCommand.shouldAutoStart(intent.action, enabled)) return

        val token = prefs.getString(StartCommand.PREF_TELEGRAM_TOKEN, "") ?: ""
        val modelPath = prefs.getString(StartCommand.PREF_MODEL_PATH, null)
            ?.takeIf { it.isNotBlank() } ?: LlmEngine.DEFAULT_MODEL_PATH
        try {
            JarvisService.start(context, token, modelPath)
        } catch (e: Exception) {
            // Never crash the app from a broadcast receiver.
            Log.e("BootReceiver", "Could not start JarvisService on ${intent.action}: ${e.message}", e)
        }
    }
}
