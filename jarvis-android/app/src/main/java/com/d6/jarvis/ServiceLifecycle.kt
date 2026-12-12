package com.d6.jarvis

/**
 * What [JarvisService.onStartCommand] / [JarvisService.onDestroy] should do, as a small state
 * machine so the crash-recovery and repeat-start edge cases are unit-tested:
 *
 *  - The service returns START_STICKY, so after the process is killed (low memory, a native crash
 *    in the model) Android restarts it with a **null intent**. That must boot from the saved
 *    settings, not sit there with no HTTP API and no Telegram bot ([Action.BOOT],
 *    [Plan.restartedAfterCrash]).
 *  - A second START while running (the app's Start button, BootReceiver after a quick reboot)
 *    must not boot twice: a second Telegram long poll gets 409 Conflict, a second HTTP server
 *    hits "address in use", a second wake lock leaks. It reloads settings instead
 *    ([Action.RECONFIGURE]).
 *  - STOP followed by onDestroy must shut down once ([Action.SHUTDOWN] then [onDestroy] false).
 *  - START after STOP (same service instance, before onDestroy) boots again with a fresh
 *    coroutine scope.
 */
class ServiceLifecycle(
    private val startAction: String = ACTION_START,
    private val stopAction: String = ACTION_STOP
) {
    companion object {
        /** Intent actions; [JarvisService.ACTION_START] / [JarvisService.ACTION_STOP] alias these. */
        const val ACTION_START = "com.d6.jarvis.START"
        const val ACTION_STOP = "com.d6.jarvis.STOP"
    }

    enum class State { IDLE, RUNNING, STOPPED }

    enum class Action {
        /** Start everything: foreground notification, wake lock, boot(). */
        BOOT,
        /** Already running: keep the foreground notification, reload settings, no second boot. */
        RECONFIGURE,
        /** Running and asked to stop: shut down, then stopSelf(). */
        SHUTDOWN,
        /** Nothing running: just stopSelf(). */
        STOP_SELF,
        /** Nothing to do. */
        IGNORE
    }

    data class Plan(val action: Action, val restartedAfterCrash: Boolean = false)

    @Volatile
    var state: State = State.IDLE
        private set

    /** How many times this instance has booted (a restart after STOP counts). */
    @Volatile
    var boots: Int = 0
        private set

    @Synchronized
    fun onStartCommand(action: String?): Plan {
        val running = state == State.RUNNING
        return when (action) {
            stopAction -> if (running) {
                state = State.STOPPED
                Plan(Action.SHUTDOWN)
            } else {
                Plan(Action.STOP_SELF)
            }
            startAction, null -> when {
                running && action == null -> Plan(Action.IGNORE)
                running -> Plan(Action.RECONFIGURE)
                else -> {
                    state = State.RUNNING
                    boots++
                    Plan(Action.BOOT, restartedAfterCrash = action == null)
                }
            }
            else -> Plan(if (running) Action.IGNORE else Action.STOP_SELF)
        }
    }

    /** True when onDestroy must run the shutdown (it did not already happen via STOP). */
    @Synchronized
    fun onDestroy(): Boolean {
        val mustShutDown = state == State.RUNNING
        state = State.STOPPED
        return mustShutDown
    }
}

/** Telegram token and model path for a boot: the START intent, else saved settings, else defaults. */
data class StartConfig(val telegramToken: String, val modelPath: String) {
    companion object {
        fun resolve(
            intentToken: String?,
            intentModelPath: String?,
            savedToken: String?,
            savedModelPath: String?,
            buildToken: String,
            defaultModelPath: String
        ): StartConfig {
            val token = listOf(intentToken, savedToken).firstOrNull { !it.isNullOrBlank() }?.trim()
                ?: buildToken
            val model = listOf(intentModelPath, savedModelPath).firstOrNull { !it.isNullOrBlank() }?.trim()
                ?: defaultModelPath
            return StartConfig(token, model)
        }
    }
}
