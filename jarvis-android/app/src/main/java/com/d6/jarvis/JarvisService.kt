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
import kotlinx.coroutines.sync.withLock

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

        const val ACTION_START = ServiceLifecycle.ACTION_START
        const val ACTION_STOP  = ServiceLifecycle.ACTION_STOP

        private const val PREF_TELEGRAM_TOKEN = "telegram_token"
        private const val PREF_MODEL_PATH = "model_path"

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
     * Logs and reports a failure in any service coroutine instead of letting it crash the
     * process (an uncaught exception in a launch{} on Dispatchers.Default kills the app, and
     * START_STICKY then restarts it into the same failure).
     */
    private val crashGuard = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "Service coroutine failed", e)
        try {
            broadcast("⚠️ Internal error: ${e.javaClass.simpleName}")
        } catch (_: Exception) {
        }
    }

    /** Recreated on each boot: shutdown() cancels it, and a later START must still launch work. */
    @Volatile
    private var serviceScope = newScope()

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashGuard)

    private val lifecycle = ServiceLifecycle()

    /** boot() and reconfigure runs one at a time, so components are never started twice. */
    private val bootMutex = kotlinx.coroutines.sync.Mutex()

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
        val plan = lifecycle.onStartCommand(intent?.action)
        Log.i(TAG, "onStartCommand action=${intent?.action} plan=${plan.action} boots=${lifecycle.boots}")
        when (plan.action) {
            ServiceLifecycle.Action.BOOT, ServiceLifecycle.Action.RECONFIGURE -> {
                // A null intent is START_STICKY's restart after the process died: boot from saved settings.
                val config = resolveStartConfig(intent)
                try {
                    startForeground(
                        NOTIF_ID,
                        buildNotification(if (plan.restartedAfterCrash) "Restarting after a crash…" else "Starting…"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } catch (e: Exception) {
                    // Android 12+ can refuse a background foreground-service start
                    // (ForegroundServiceStartNotAllowedException) on a sticky restart. Crashing here
                    // would just restart into the same refusal: keep serving as a plain service.
                    Log.w(TAG, "startForeground refused: ${e.message}")
                }
                if (plan.action == ServiceLifecycle.Action.BOOT) {
                    if (!serviceScope.isActive) serviceScope = newScope()
                    acquireWakeLock()
                    if (plan.restartedAfterCrash) Log.w(TAG, "Restarted by the system after the process died")
                }
                // Settings may have changed since onCreate (service kept alive by START_STICKY).
                gatewayClient.shutdown()
                gatewayClient = buildGatewayClient()
                serviceScope.launch {
                    bootMutex.withLock { boot(config.telegramToken, config.modelPath, plan.restartedAfterCrash) }
                }
            }
            ServiceLifecycle.Action.SHUTDOWN -> {
                shutdown()
                stopSelf()
            }
            ServiceLifecycle.Action.STOP_SELF -> stopSelf()
            ServiceLifecycle.Action.IGNORE -> Unit
        }
        return START_STICKY
    }

    /** Telegram token + model path: the START intent, else what MainActivity saved, else build defaults. */
    private fun resolveStartConfig(intent: Intent?): StartConfig {
        val prefs = getSharedPreferences(GatewayConfig.PREFS, Context.MODE_PRIVATE)
        return StartConfig.resolve(
            intentToken = intent?.getStringExtra(EXTRA_TOKEN),
            intentModelPath = intent?.getStringExtra(EXTRA_MODEL_PATH),
            savedToken = prefs.getString(PREF_TELEGRAM_TOKEN, null),
            savedModelPath = prefs.getString(PREF_MODEL_PATH, null),
            buildToken = BuildConfig.TELEGRAM_BOT_TOKEN,
            defaultModelPath = LlmEngine.DEFAULT_MODEL_PATH
        )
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
        // After ACTION_STOP the shutdown already ran: do not stop everything (and broadcast) twice.
        if (lifecycle.onDestroy()) shutdown()
        super.onDestroy()
        Log.d(TAG, "Service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Boot sequence
    // ------------------------------------------------------------------

    private suspend fun boot(telegramToken: String, modelPath: String, restartedAfterCrash: Boolean = false) {
        // A reconfigure (second START) replaces the running bot and HTTP server instead of
        // starting duplicates (409 Conflict on Telegram, "address in use" on :9090).
        stopComponents()
        currentModelPath = modelPath
        if (restartedAfterCrash) broadcast("↻ Restarted after the app was stopped by the system")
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
                onLoadModel = { startModelLoad(modelPath, "via /load-model") }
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
                // Track it before anything else can throw, so stopComponents() can always stop it.
                telegramBot = bot

                val botName = withContext(Dispatchers.IO) { bot.getBotInfo() }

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
                if (!llmEngine.isReady && !startModelLoad(currentModelPath, "via !use local")) {
                    return "Switching to Local LLM mode... (model load already in progress)"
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
        } catch (e: InferenceBusyException) {
            "⏳ The local model is still busy with an earlier message. Try again in a minute."
        } catch (e: InferenceTimeoutException) {
            "⌛ The local model took too long (over ${e.timeoutMs / 1000}s) and the reply was dropped. Try a shorter message."
        } catch (e: InferenceClosedException) {
            "The local model is reloading or shutting down. Try again shortly."
        } catch (e: IllegalStateException) {
            BackendRouter.unavailableMessage(preferGateway)
        }
    }

    /** Model path of the current boot (from the START intent or saved settings). */
    @Volatile
    private var currentModelPath: String = LlmEngine.DEFAULT_MODEL_PATH

    /**
     * Starts a background model load unless one is already running (single flight: two
     * concurrent native loads leak GPU/NPU memory). Returns false when one was already running.
     */
    private fun startModelLoad(modelPath: String, why: String): Boolean {
        if (!llmEngine.loadGate.tryBegin()) {
            Log.i(TAG, "Model load ($why) skipped: already loading")
            return false
        }
        try {
            serviceScope.launch {
                try {
                    broadcast("Loading local LLM ($why)…")
                    llmEngine.initialize(modelPath, LlmEngine.Companion.BackendPreference.AUTO)
                    broadcast("${llmEngine.getStatus()} ✓")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = "Model load failed: ${e.message}"
                    broadcast(msg)
                    Log.e(TAG, msg, e)
                } finally {
                    llmEngine.loadGate.end()
                }
            }
        } catch (e: Exception) {
            llmEngine.loadGate.end()
            throw e
        }
        return true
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

    private fun shutdown() {
        Log.d(TAG, "Shutting down")
        stopComponents()
        llmEngine.shutdown()
        gatewayClient.shutdown()
        serviceScope.cancel()
        releaseWakeLock()
        broadcast("Stopped")
    }

    /** Stops the bot, HTTP server and monitors. Idempotent; each step is isolated so one failure cannot skip the rest. */
    private fun stopComponents() {
        fun step(name: String, block: () -> Unit) = try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "stop $name failed: ${e.message}")
        }
        step("gateway monitor") { gatewayMonitorJob?.cancel(); gatewayMonitorJob = null }
        step("power monitor") { powerMonitorJob?.cancel(); powerMonitorJob = null }
        step("network watcher") { networkWatcher?.stop(); networkWatcher = null }
        step("telegram") { telegramBot?.stop(); telegramBot = null }
        step("http") { httpServer?.stop(); httpServer = null }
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

    private fun acquireWakeLock() {
        // A held lock is reused: a second acquire() would leak it (it is reference counted).
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Jarvis::InferenceLock"
        ).also { it.acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }
}
