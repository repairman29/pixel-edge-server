package com.d6.jarvis

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What JarvisService should do with an onStartCommand intent. Pure, so the crash-recovery
 * rules are unit-tested:
 *
 *  - ACTION_START: start with the intent's settings (token falls back to the build's).
 *  - ACTION_STOP: stop.
 *  - **null intent: the system restarted the sticky service after killing the process** (low
 *    memory, a crash, the phantom-process killer). Restart from the saved settings. This used
 *    to match no branch, leaving a "running" service with no HTTP API and no bot.
 *  - Anything else: ignore.
 */
sealed class StartCommand {
    data class Start(val telegramToken: String, val modelPath: String, val restartedBySystem: Boolean) : StartCommand()
    object Stop : StartCommand()
    object Ignore : StartCommand()

    companion object {
        const val ACTION_START = "com.d6.jarvis.START"
        const val ACTION_STOP = "com.d6.jarvis.STOP"

        /** Pref: false after the user pressed Stop; the boot/update receiver then stays quiet. */
        const val PREF_SERVICE_ENABLED = "service_enabled"
        const val PREF_TELEGRAM_TOKEN = "telegram_token"
        const val PREF_MODEL_PATH = "model_path"

        fun resolve(
            action: String?,
            intentPresent: Boolean,
            extraToken: String?,
            extraModelPath: String?,
            savedToken: String?,
            savedModelPath: String?,
            buildToken: String,
            defaultModelPath: String
        ): StartCommand = when {
            !intentPresent -> Start(
                telegramToken = savedToken?.takeIf { it.isNotBlank() } ?: buildToken,
                modelPath = savedModelPath?.takeIf { it.isNotBlank() } ?: defaultModelPath,
                restartedBySystem = true
            )
            action == ACTION_START -> Start(
                telegramToken = extraToken?.takeIf { it.isNotEmpty() } ?: buildToken,
                modelPath = extraModelPath?.takeIf { it.isNotBlank() } ?: defaultModelPath,
                restartedBySystem = false
            )
            action == ACTION_STOP -> Stop
            else -> Ignore
        }

        /**
         * Should BOOT_COMPLETED / MY_PACKAGE_REPLACED start the service? Yes unless the user
         * stopped it ([PREF_SERVICE_ENABLED] = false). Absent pref = yes (older installs).
         */
        fun shouldAutoStart(action: String?, serviceEnabled: Boolean?): Boolean =
            action in AUTO_START_ACTIONS && serviceEnabled != false

        val AUTO_START_ACTIONS = setOf(
            "android.intent.action.BOOT_COMPLETED",
            "android.intent.action.MY_PACKAGE_REPLACED"
        )
    }
}

/**
 * Runs JarvisService's boot sequence one at a time. A new [restart] cancels the boot in
 * progress, waits for it to end, runs [teardown] (stop the old bot, HTTP server, monitors), then
 * boots. Without this a second ACTION_START (button tapped twice, boot receiver + activity, a
 * settings change) ran a second boot next to the first: a second Telegram poller on the same
 * token (409 conflicts forever, the first one leaked) and a second HTTP server failing to bind.
 */
class BootSequencer(private val scope: CoroutineScope) {
    private val mutex = Mutex()
    private var current: Job? = null

    @Synchronized
    fun restart(teardown: suspend () -> Unit, boot: suspend () -> Unit): Job {
        val previous = current
        previous?.cancel()
        val job = scope.launch {
            previous?.join()
            mutex.withLock {
                teardown()
                boot()
            }
        }
        current = job
        return job
    }

    @Synchronized
    fun cancel() {
        current?.cancel()
        current = null
    }
}
