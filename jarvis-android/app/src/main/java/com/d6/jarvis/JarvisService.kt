package com.d6.jarvis

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

/**
 * The heart of everything.
 *
 * Foreground service that:
 *  1. Connects to the gateway in Termux (URL + token from settings; default
 *     127.0.0.1:18790) and keeps probing it
 *     (see [GatewayHealthMonitor]) so it reconnects when the gateway restarts
 *  2. Falls back to local MediaPipe LLM if gateway unavailable
 *  3. Starts the HTTP API server (port 9090)
 *  4. Starts Telegram bot long polling
 *  5. Keeps a WakeLock so operations don't stall when screen is off
 *
 * Start it via:
 *   JarvisService.start(context, token, modelPath)
 *
 * Stop it via:
 *   JarvisService.stop(context)
 */
class JarvisService : Service() {

    companion object {
        private const val TAG = "JarvisService"
        private const val NOTIF_CHANNEL_ID = "jarvis_channel"
        private const val NOTIF_ID = 1001
        private const val HTTP_PORT = 9090
        private const val POWER_CHECK_INTERVAL_MS = 60_000L
        private val TELEGRAM_ACCESS = TelegramAccess.parse(BuildConfig.TELEGRAM_ALLOWED_USERS)

        const val EXTRA_TOKEN = "telegram_token"
        const val EXTRA_MODEL_PATH = "model_path"

        const val ACTION_START = StartCommand.ACTION_START
        const val ACTION_STOP  = StartCommand.ACTION_STOP

        // Broadcast actions so MainActivity can update its UI
        const val BROADCAST_STATUS = "com.d6.jarvis.STATUS"
        const val STATUS_KEY = "status"

        fun start(context: Context, token: String, modelPath: String) {
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TOKEN, token)
                putExtra(EXTRA_MODEL_PATH, modelPath)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    /**
     * Recreated by [ensureScope] after a shutdown: a START that arrives after STOP (before
     * onDestroy) used to launch boot() into the cancelled scope, where it silently never ran.
     * The handler logs a failure in any service coroutine instead of letting it kill the process.
     */
    @Volatile
    private var serviceScope = newScope()
    private var bootSequencer = BootSequencer(serviceScope)
    private val stopped = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun newScope() = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Uncaught error in a service task (service keeps running)", e)
            broadcast("⚠️ Internal error: ${e.javaClass.simpleName}: ${e.message}")
        }
    )

    private fun ensureScope() {
        if (!serviceScope.isActive) {
            serviceScope = newScope()
            bootSequencer = BootSequencer(serviceScope)
        }
    }

    // Gateway integration (new)
    private lateinit var toolExecutor: ToolExecutor
    private lateinit var gatewayClient: GatewayClient
    
    // Fallback local LLM
    private lateinit var llmEngine: LlmEngine
    
    // Legacy bridges
    private lateinit var termuxBridge: TermuxBridge
    private lateinit var termuxIntegration: TermuxIntegration
    
    private var httpServer: HttpApiServer? = null
    private var telegramBot: TelegramBot? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** User preference (`!use gateway` / `!use local`). Live availability is gatewayClient.isAvailable. */
    @Volatile
    private var preferGateway = true

    @Volatile
    private var availableTools: List<Map<String, Any>> = emptyList()

    private var gatewayMonitorJob: Job? = null

    // Thermal/battery guardrails for on-device inference, and default-network tracking
    private lateinit var deviceSensors: DeviceSensors
    private val powerGuard = PowerGuard()
    private var powerMonitorJob: Job? = null
    private var networkWatcher: NetworkWatcher? = null
    private val startedAtMs = System.currentTimeMillis()

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        
        // Initialize components
        toolExecutor = ToolExecutor(applicationContext)
        gatewayClient = buildGatewayClient()
        availableTools = gatewayClient.getTools()
        llmEngine = LlmEngine(applicationContext)
        deviceSensors = DeviceSensors(applicationContext)
        termuxBridge = TermuxBridge(applicationContext)
        termuxIntegration = TermuxIntegration(applicationContext)
        
        Log.d(TAG, "Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences(GatewayConfig.PREFS, Context.MODE_PRIVATE)
        val command = StartCommand.resolve(
            action = intent?.action,
            intentPresent = intent != null,
            extraToken = intent?.getStringExtra(EXTRA_TOKEN),
            extraModelPath = intent?.getStringExtra(EXTRA_MODEL_PATH),
            savedToken = prefs.getString(StartCommand.PREF_TELEGRAM_TOKEN, null),
            savedModelPath = prefs.getString(StartCommand.PREF_MODEL_PATH, null),
            buildToken = BuildConfig.TELEGRAM_BOT_TOKEN,
            defaultModelPath = LlmEngine.DEFAULT_MODEL_PATH
        )
        when (command) {
            is StartCommand.Start -> {
                if (command.restartedBySystem) Log.w(TAG, "Restarted by the system after the process was killed")
                stopped.set(false)
                ensureScope()
                if (!goForeground()) {
                    // Not allowed to run in the foreground right now: don't half-start.
                    stopSelf()
                    return START_NOT_STICKY
                }
                acquireWakeLock()
                bootSequencer.restart(
                    teardown = { stopComponents() },
                    boot = {
                        // Settings may have changed since the last boot (START_STICKY keeps us alive).
                        gatewayClient.shutdown()
                        gatewayClient = buildGatewayClient()
                        boot(command.telegramToken, command.modelPath)
                    }
                )
            }
            StartCommand.Stop -> {
                shutdown()
                stopSelf()
                return START_NOT_STICKY
            }
            StartCommand.Ignore -> Log.w(TAG, "Ignoring unknown action ${intent?.action}")
        }
        return START_STICKY
    }

    /**
     * startForeground can throw on Android 12+ when the start isn't allowed from the background
     * (ForegroundServiceStartNotAllowedException), e.g. a sticky restart in some states. An
     * uncaught throw here crashed the process, and the next sticky restart crashed again.
     */
    private fun goForeground(): Boolean = try {
        startForeground(NOTIF_ID, buildNotification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        true
    } catch (e: Exception) {
        Log.e(TAG, "Cannot enter the foreground: ${e.message}", e)
        false
    }

    /** Gateway URL + token from the app's private prefs, falling back to defaults. */
    private fun buildGatewayClient(): GatewayClient {
        val prefs = getSharedPreferences(GatewayConfig.PREFS, Context.MODE_PRIVATE)
        val url = GatewayConfig.normalizeUrl(prefs.getString(GatewayConfig.PREF_GATEWAY_URL, null))
            ?: GatewayConfig.DEFAULT_URL
        val token = GatewayConfig.resolveToken(
            prefs.getString(GatewayConfig.PREF_GATEWAY_TOKEN, null),
            BuildConfig.GATEWAY_API_KEY
        )
        return GatewayClient(url, toolExecutor, token)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
        Log.d(TAG, "Service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Boot sequence
    // ------------------------------------------------------------------

    /** The model file chosen in the app (start intent / prefs); loads use it, not the default. */
    @Volatile
    private var configuredModelPath: String = LlmEngine.DEFAULT_MODEL_PATH

    /** Loads the local model in the background unless a load is already running. */
    private fun loadLocalModel(trigger: String) {
        if (llmEngine.isLoading) {
            broadcast("Local LLM is already loading…")
            return
        }
        val path = configuredModelPath
        serviceScope.launch {
            broadcast("Loading local LLM ($trigger)…")
            try {
                if (llmEngine.initialize(path, LlmEngine.Companion.BackendPreference.AUTO)) {
                    broadcast(if (llmEngine.isReady) "✓ ${llmEngine.getStatus()}" else "Local LLM load cancelled")
                } else {
                    broadcast("Local LLM is already loading…")
                }
            } catch (e: Exception) {
                val msg = "❌ Failed to load local LLM from $path: ${e.message}"
                broadcast(msg)
                Log.e(TAG, msg, e)
            }
        }
    }

    private suspend fun boot(telegramToken: String, modelPath: String) {
        configuredModelPath = modelPath
        broadcast("Initializing services…")
        updateNotification("Initializing services…")

        // 1. Check gateway availability
        broadcast("Checking gateway at ${gatewayClient.url}…")
        if (gatewayClient.tokenRejected) {
            broadcast("⚠️ Gateway token contains spaces or control characters; sending none")
        }
        val gatewayAvailable = gatewayClient.checkHealth()
        
        if (gatewayAvailable) {
            broadcast("✓ Gateway connected (OpenClaw)")
            broadcast("✓ Loaded ${availableTools.size} tools")
        } else {
            broadcast("⚠️ Gateway unavailable - start it in Termux at ${gatewayClient.url} (retrying in background)")
            updateNotification("⚠️ Waiting for OpenClaw gateway…")
        }
        startGatewayMonitor(gatewayAvailable)
        startPowerMonitor()
        startNetworkWatcher()

        // 2. Load local LLM as fallback (disabled to prevent crashes; use "!use local" in Telegram to load on demand)
        // if (!useGateway) {
        //     broadcast("Loading local LLM (fallback)…")
        //     try {
        //         llmEngine.initialize(modelPath, LlmEngine.Companion.BackendPreference.AUTO)
        //         broadcast("${llmEngine.getStatus()} ✓")
        //     } catch (e: Exception) {
        //         val msg = "Model load failed: ${e.message}"
        //         broadcast(msg)
        //         Log.e(TAG, msg, e)
        //     }
        // }

        // 3. Start HTTP server (with /load-model so you can trigger model load without Telegram)
        try {
            httpServer = HttpApiServer(
                HTTP_PORT, llmEngine,
                diagnostics = ::diagnostics,
                admitLocal = { powerGuard.admit(deviceSensors.read(), System.currentTimeMillis()) },
                localBlocked = { !powerDecision().allowsLocalInference },
                refundLocal = { powerGuard.refund(it) },
                onLoadModel = {
                    loadLocalModel("via /load-model")
                }
            ).also { it.start() }
            broadcast("HTTP API on :$HTTP_PORT ✓")
            Log.d(TAG, "HTTP server started on port $HTTP_PORT")
        } catch (e: Exception) {
            Log.e(TAG, "HTTP server failed to start", e)
            broadcast("HTTP server error: ${e.message}")
        }

        // 4. Start Telegram bot (skip if gateway is handling Telegram)
        if (telegramToken.isNotBlank() && !gatewayAvailable) {
            if (!TELEGRAM_ACCESS.isConfigured) {
                broadcast("⚠️ jarvis.telegramAllowedUsers not set: device commands (!shell, !exec, …) are disabled over Telegram")
            }
            try {
                val bot = TelegramBot(
                    token = telegramToken,
                    isAllowedSender = TELEGRAM_ACCESS::mayChat,
                    onMessage = { chatId, userId, text -> handleMessage(chatId, userId, text) }
                )
                bot.start(serviceScope)

                val botName = withContext(Dispatchers.IO) { bot.getBotInfo() }
                telegramBot = bot

                val backend = if (gatewayClient.isAvailable) "OpenClaw Gateway" else "Local NPU"
                val status = "Telegram ${botName ?: "connected"} ✓ ($backend)"
                broadcast(status)
                updateNotification("🟢 Running — $status")
                Log.d(TAG, status)

            } catch (e: Exception) {
                Log.e(TAG, "Telegram bot failed", e)
                broadcast("Telegram error: ${e.message}")
                updateNotification("⚠️ Running (Telegram error)")
            }
        } else if (gatewayAvailable) {
            broadcast("Gateway connected — Telegram handled by OpenClaw")
            updateNotification("🟢 Running — Gateway (Telegram via OpenClaw)")
        } else {
            broadcast("No Telegram token — HTTP only")
            updateNotification("🟢 Running — HTTP only")
        }
    }

    // ------------------------------------------------------------------
    // Gateway reconnect loop
    // ------------------------------------------------------------------

    /** Last gateway state shown to the user; the monitor only announces changes. */
    @Volatile
    private var lastAnnouncedGateway: Boolean? = null

    private fun startGatewayMonitor(initiallyAvailable: Boolean) {
        gatewayMonitorJob?.cancel()
        lastAnnouncedGateway = initiallyAvailable
        val monitor = GatewayHealthMonitor(
            probe = { gatewayClient.checkHealth() },
            onChange = { available -> onGatewayAvailabilityChanged(available) }
        )
        gatewayMonitorJob = serviceScope.launch {
            // The boot probe just ran; give the gateway a moment before re-probing.
            delay(if (initiallyAvailable) 30_000L else 2_000L)
            monitor.run()
        }
    }

    private fun onGatewayAvailabilityChanged(available: Boolean) {
        if (lastAnnouncedGateway == available) return
        lastAnnouncedGateway = available
        if (available) {
            Log.i(TAG, "gateway_state=up url=${gatewayClient.url}")
            broadcast("✓ Gateway reconnected (OpenClaw)")
            updateNotification("🟢 Running — Gateway reconnected")
        } else {
            Log.w(TAG, "gateway_state=down url=${gatewayClient.url} error=${gatewayClient.lastError}")
            broadcast("⚠️ Gateway offline — using local fallback when loaded, retrying in background")
            updateNotification("⚠️ Gateway offline — retrying…")
        }
    }

    // ------------------------------------------------------------------
    // Thermal / battery guard and network tracking
    // ------------------------------------------------------------------

    private fun powerDecision(): PowerGuard.Decision = powerGuard.evaluate(deviceSensors.read())

    /** Local model loaded and not paused by the guard. */
    private fun localUsable(): Boolean = llmEngine.isReady && powerDecision().allowsLocalInference

    /** Re-reads the sensors every minute and announces guard level changes. */
    private fun startPowerMonitor() {
        powerMonitorJob?.cancel()
        powerMonitorJob = serviceScope.launch {
            var last: PowerGuard.Level? = null
            while (isActive) {
                val d = try { powerDecision() } catch (e: Exception) { null }
                if (d != null && d.level != last) {
                    if (last != null || d.level != PowerGuard.Level.OK) {
                        val why = d.reasons.joinToString("; ")
                        Log.i(TAG, "power_guard=${d.level.name.lowercase()} reasons=$why")
                        when (d.level) {
                            PowerGuard.Level.BLOCK -> {
                                broadcast("🔥 Local inference paused: $why")
                                updateNotification("⚠️ Local inference paused (thermal/battery)")
                            }
                            PowerGuard.Level.THROTTLE -> broadcast("🌡️ Local inference throttled: $why")
                            PowerGuard.Level.OK -> broadcast("✓ Thermal/battery back to normal")
                        }
                    }
                    last = d.level
                }
                delay(POWER_CHECK_INTERVAL_MS)
            }
        }
    }

    /** Wakes the Telegram long poll as soon as Wi-Fi / cellular / Tailscale comes back or switches. */
    private fun startNetworkWatcher() {
        networkWatcher?.stop()
        networkWatcher = try {
            NetworkWatcher(applicationContext) { prev, cur ->
                Log.i(TAG, "network ${prev?.transports()} -> ${cur.transports()} online=${cur.online}")
                if (NetworkSnapshot.shouldReconnect(prev, cur)) telegramBot?.onNetworkChanged()
            }.also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "network watcher unavailable: ${e.message}")
            null
        }
    }

    /** Structured health snapshot for GET /health and /status. Contains no secrets. */
    private fun diagnostics(): org.json.JSONObject = org.json.JSONObject().apply {
        val decision = powerDecision()
        put("uptime_ms", System.currentTimeMillis() - startedAtMs)
        put("prefer_gateway", preferGateway)
        put(
            "active_backend",
            BackendRouter.choose(preferGateway, gatewayClient.isAvailable, localUsable()).name.lowercase()
        )
        put("gateway", gatewayClient.diagnostics())
        put("device", deviceSensors.read().toJson())
        put("guard", powerGuard.toJson(decision))
        networkWatcher?.let { put("network", it.diagnostics()) }
        put("telegram", (telegramBot?.diagnostics() ?: org.json.JSONObject().put("running", false)).apply {
            put("allowlist_configured", TELEGRAM_ACCESS.isConfigured)
        })
    }

    // ------------------------------------------------------------------
    // Message handler — called for every Telegram message
    // ------------------------------------------------------------------

    private suspend fun handleMessage(chatId: Long, userId: Long?, text: String): String {
        Log.d(TAG, "Handling message from user=$userId (${text.length} chars)")

        val trusted = TELEGRAM_ACCESS.mayControlDevice(userId)
        if (TelegramAccess.isPrivileged(text) && !trusted) {
            return if (TELEGRAM_ACCESS.isConfigured) {
                "⛔ Not allowed."
            } else {
                "⛔ Device commands are disabled until an allowlist is configured.\n" +
                    "Set jarvis.telegramAllowedUsers=<your Telegram user id> in local.properties and rebuild."
            }
        }

        // Built-in commands
        return when {
            text.startsWith("/start") -> {
                val backend = if (gatewayClient.isAvailable) "OpenClaw Gateway (InferrLM)" else "Pixel NPU"
                "👋 Jarvis online using $backend.\n\nAvailable commands:\n" +
                "/status - System status\n" +
                "/model - Model info\n" +
                "/gateway - Gateway status\n" +
                "!shell <cmd> - Run shell command\n" +
                "!ls <path> - List directory\n" +
                "!system - System info"
            }
            text.startsWith("/status") -> buildStatusMessage()
            text.startsWith("/model") -> {
                if (llmEngine.isReady) llmEngine.getStatus()
                else if (gatewayClient.isAvailable) "Using OpenClaw Gateway - no local model loaded"
                else "Model not loaded. Error: ${llmEngine.loadError}"
            }
            text.startsWith("/gateway") -> {
                val available = gatewayClient.checkHealth()
                val tools = if (available) availableTools.size else 0
                buildString {
                    append("🔗 Gateway Status\n")
                    append("================\n")
                    append("URL: ${gatewayClient.url}\n")
                    append("Token: ${if (gatewayClient.hasToken) "set" else "none"}\n")
                    append("Available: ${if (available) "✓" else "✗"}\n")
                    append("Tools loaded: $tools\n")
                    append("Preferred mode: ${if (preferGateway) "Gateway" else "Local LLM"}\n")
                    gatewayClient.lastLatencyMs?.let { append("Latency: ${it}ms\n") }
                    if (gatewayClient.consecutiveFailures > 0) {
                        append("Consecutive failures: ${gatewayClient.consecutiveFailures}\n")
                    }
                    gatewayClient.lastError?.let { append("Last error: $it\n") }
                }
            }
            text.equals("!use gateway", ignoreCase = true) -> {
                preferGateway = true
                serviceScope.launch {
                    val available = gatewayClient.checkHealth()
                    broadcast(if (available) "✓ Switched to Gateway mode" else "⚠️ Gateway unavailable, staying local")
                }
                "Switching to Gateway mode..."
            }
            text.equals("!use local", ignoreCase = true) -> {
                preferGateway = false
                val decision = powerDecision()
                if (!decision.allowsLocalInference) {
                    return "Local LLM paused by the thermal/battery guard: ${decision.reasons.joinToString("; ")}. " +
                        "It will be allowed again once the phone cools down / charges."
                }
                if (!llmEngine.isReady) {
                    loadLocalModel("via !use local")
                }
                "Switching to Local LLM mode..."
            }
            // Direct tool commands (execute locally)
            text.startsWith("!shell ") -> {
                val cmd = text.removePrefix("!shell ")
                termuxBridge.executeShell(cmd)
            }
            text.startsWith("!ls ") -> {
                val path = text.removePrefix("!ls ")
                termuxBridge.listDirectory(path)
            }
            text.startsWith("!system") -> {
                termuxBridge.getSystemInfo()
            }
            text.startsWith("!ping ") -> {
                val host = text.removePrefix("!ping ")
                termuxBridge.ping(host)
            }
            text.startsWith("!python ") -> {
                val code = text.removePrefix("!python ")
                termuxBridge.executePython(code)
            }
            text.startsWith("!read ") -> {
                val path = text.removePrefix("!read ")
                termuxBridge.readFile(path)
            }
            text.startsWith("!write ") -> {
                // Format: !write <path> | <content>
                val parts = text.removePrefix("!write ").split("|", limit = 2)
                if (parts.size == 2) {
                    termuxBridge.writeFile(parts[0].trim(), parts[1].trim())
                } else {
                    "Usage: !write <path> | <content>"
                }
            }
            text.startsWith("!find ") -> {
                val pattern = text.removePrefix("!find ")
                termuxBridge.findFiles(pattern)
            }
            text.startsWith("!exec ") -> {
                val scriptPath = text.removePrefix("!exec ")
                termuxBridge.runScript(scriptPath)
            }
            // Chat - gateway when up, local LLM otherwise
            else -> chat(text, allowTools = trusted)
        }
    }

    /**
     * Routes a chat message to the gateway or the local model. If the gateway
     * drops mid-request, falls back to the local model instead of returning an error.
     * Untrusted senders get no tools: the gateway's tool loop can run shell commands.
     */
    private suspend fun chat(text: String, allowTools: Boolean): String {
        when (BackendRouter.choose(preferGateway, gatewayClient.isAvailable, localUsable())) {
            BackendRouter.Backend.GATEWAY -> {
                val messages = listOf(
                    mapOf("role" to "system", "content" to buildSystemPrompt(allowTools)),
                    mapOf("role" to "user", "content" to text)
                )
                try {
                    return gatewayClient.chat(messages, if (allowTools) availableTools else null)
                } catch (e: GatewayUnavailableException) {
                    Log.w(TAG, "Gateway dropped mid-chat, falling back: ${e.message}")
                    if (!llmEngine.isReady) return BackendRouter.unavailableMessage(preferGateway)
                }
            }
            BackendRouter.Backend.LOCAL -> Unit
            BackendRouter.Backend.NONE -> {
                if (llmEngine.isReady) powerGuard.lastDecision.takeIf { !it.allowsLocalInference }?.let {
                    return "⚠️ Gateway unavailable and local inference is paused (${it.reasons.joinToString("; ")})."
                }
                return BackendRouter.unavailableMessage(preferGateway)
            }
        }

        val admission = powerGuard.admit(deviceSensors.read(), System.currentTimeMillis())
        if (!admission.allowed) return "⚠️ ${admission.reason}"

        val prompt = llmEngine.buildChatPrompt(
            listOf("system" to buildSystemPrompt(allowTools = false), "user" to text)
        )
        return try {
            llmEngine.generate(prompt)
        } catch (e: ModelBusyException) {
            powerGuard.refund(admission) // nothing ran: don't spend the throttle cooldown
            "⏳ The local model is busy with another reply. Try again in ${PowerGuard.retryAfterSeconds(e.retryAfterMs)}s."
        } catch (e: ModelTimeoutException) {
            "⏱️ The local model didn't answer within ${e.timeoutMs / 1000}s. Try a shorter message, or `!use gateway`."
        } catch (e: ModelNotLoadedException) {
            powerGuard.refund(admission)
            BackendRouter.unavailableMessage(preferGateway)
        }
    }

    private fun buildSystemPrompt(allowTools: Boolean = true): String {
        val tools = if (!allowTools) "none" else availableTools.joinToString(", ") {
            (it["function"] as? Map<*, *>)?.get("name")?.toString() ?: "unknown"
        }
        
        return """You are Jarvis, an AI assistant running on a Pixel 8 Pro.
            |You have access to the following tools: $tools
            |
            |When you need to use a tool, you'll receive a tool call and can execute it.
            |Keep responses concise and helpful.
            |Current time: ${java.util.Date()}
        """.trimMargin()
    }

    private fun buildStatusMessage(): String {
        val sb = StringBuilder("📊 Jarvis Status\n\n")
        
        sb.append("🔗 Gateway: ${if (gatewayClient.isAvailable) "✓ Connected" else "✗ Unavailable"}\n")
        if (gatewayClient.isAvailable) {
            sb.append("   Tools: ${availableTools.size}\n")
        } else {
            gatewayClient.lastError?.let { sb.append("   Last error: $it\n") }
        }
        
        sb.append("🧠 Local LLM: ${if (llmEngine.isReady) llmEngine.getStatus() else "Not loaded"}\n")
        sb.append("   Preferred: ${if (preferGateway) "Gateway (OpenClaw)" else "Local NPU"}\n")
        sb.append("   Active: ${BackendRouter.choose(preferGateway, gatewayClient.isAvailable, localUsable()).name.lowercase()}\n")
        val guard = powerGuard.lastDecision
        sb.append("🌡️ Power guard: ${guard.level.name.lowercase()}${if (guard.reasons.isEmpty()) "" else " (" + guard.reasons.joinToString("; ") + ")"}\n")
        sb.append("🌐 HTTP: ${if (httpServer != null) "127.0.0.1:$HTTP_PORT ✓" else "Not running"}\n")
        sb.append("📨 Telegram: ${if (telegramBot?.isRunning == true) "Connected ✓" else "Not connected"}\n")
        if (!TELEGRAM_ACCESS.isConfigured) sb.append("   ⚠️ No allowlist: device commands disabled\n")
        
        if (llmEngine.loadError != null) sb.append("❌ Local LLM Error: ${llmEngine.loadError}\n")
        
        sb.append("\n💡 Commands:\n")
        sb.append("  /gateway - Gateway status\n")
        sb.append("  !use gateway - Switch to gateway mode\n")
        sb.append("  !use local - Switch to local LLM\n")
        
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // Shutdown
    // ------------------------------------------------------------------

    /** Stops everything boot() starts. Safe to call repeatedly and before boot ever ran. */
    private fun stopComponents() {
        gatewayMonitorJob?.cancel()
        gatewayMonitorJob = null
        powerMonitorJob?.cancel()
        powerMonitorJob = null
        networkWatcher?.stop()
        networkWatcher = null
        telegramBot?.stop()
        telegramBot = null
        try {
            httpServer?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "HTTP server stop failed: ${e.message}")
        }
        httpServer = null
    }

    /** ACTION_STOP then onDestroy both land here; only the first call does the work. */
    private fun shutdown() {
        if (!stopped.compareAndSet(false, true)) return
        Log.d(TAG, "Shutting down")
        bootSequencer.cancel()
        stopComponents()
        llmEngine.shutdown() // waits for a running generation before closing the native model
        gatewayClient.shutdown()
        serviceScope.cancel()
        releaseWakeLock()
        broadcast("Stopped")
    }

    // ------------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIF_CHANNEL_ID,
            "Jarvis Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Jarvis OpenClaw agent service"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val stopIntent = Intent(this, JarvisService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setContentTitle("Jarvis (OpenClaw)")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPending)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(status: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(status))
    }

    // ------------------------------------------------------------------
    // Broadcast status to MainActivity
    // ------------------------------------------------------------------

    private fun broadcast(status: String) {
        Log.d(TAG, "Status: $status")
        val intent = Intent(BROADCAST_STATUS).apply {
            putExtra(STATUS_KEY, status)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    // ------------------------------------------------------------------
    // WakeLock — keeps CPU alive during operations
    // ------------------------------------------------------------------

    /** Idempotent: a second START used to create and leak a second, never-released wakelock. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Jarvis::InferenceLock"
        ).also {
            it.setReferenceCounted(false)
            it.acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }
}
