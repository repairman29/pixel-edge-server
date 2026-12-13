package com.d6.jarvis

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared helpers for the cross-language contract tests. The fixtures live in <repo>/contracts
 * and are also read by pixel-agent-v2's Python and Rust tests. The runner passes the repo root
 * as -Djarvis.repoRoot; from an IDE, the working directory is used as a fallback.
 */
object Contracts {
    val repoRoot: File by lazy {
        System.getProperty("jarvis.repoRoot")?.let(::File)
            ?: generateSequence(File("").absoluteFile) { it.parentFile }
                .first { File(it, "contracts").isDirectory }
    }

    fun load(name: String): JSONObject = JSONObject(File(repoRoot, "contracts/$name").readText())

    /** "choices.0.message.content" -> value, or null when any step is missing. */
    fun path(doc: Any?, path: String): Any? = path.split('.').fold(doc) { cur, part ->
        when (cur) {
            is JSONObject -> if (cur.has(part)) cur.get(part) else return null
            is JSONArray -> part.toIntOrNull()?.takeIf { it in 0 until cur.length() }?.let { cur.get(it) } ?: return null
            else -> return null
        }
    }

    fun case(api: JSONObject, name: String): JSONObject {
        val cases = api.getJSONArray("cases")
        return (0 until cases.length()).map { cases.getJSONObject(it) }.first { it.getString("name") == name }
    }
}

/** A scriptable stand-in for LlmEngine. */
class FakeModel : LocalModel {
    @Volatile var ready = true
    @Volatile var failure: Throwable? = null
    @Volatile var reply: (String) -> String = { "JARVIS:pong" }
    val generations = AtomicInteger()

    override val isReady: Boolean get() = ready
    override val isLoading: Boolean = false
    override val loadError: String? = null

    override suspend fun generate(prompt: String): String {
        if (!ready) throw ModelNotLoadedException()
        failure?.let { throw it }
        generations.incrementAndGet()
        return reply(prompt)
    }
}

/** Battery/thermal readings the test controls, plus a controllable clock. */
class FakeSensors(@Volatile var snapshot: DeviceSnapshot = DeviceSnapshot(batteryPct = 80, charging = false, batteryTempC = 30.0, thermalStatus = ThermalStatus.NONE)) {
    @Volatile var nowMs: Long = 0
    fun setTemp(c: Double) {
        snapshot = snapshot.copy(batteryTempC = c)
    }
}

/** A real HttpApiServer (NanoHTTPD on a free loopback port) wired the way JarvisService does it. */
class JarvisUnderTest(
    val model: LocalModel = FakeModel(),
    val guard: PowerGuard = PowerGuard(),
    val sensors: FakeSensors = FakeSensors(),
    maxConnections: Int = BoundedAsyncRunner.DEFAULT_MAX_CONNECTIONS
) : AutoCloseable {
    val fake: FakeModel get() = model as FakeModel
    val admissions = AtomicInteger()
    val port = freePort()
    val url = "http://127.0.0.1:$port"
    private val server = HttpApiServer(
        port, model,
        admitLocal = {
            admissions.incrementAndGet()
            guard.admit(sensors.snapshot, sensors.nowMs)
        },
        localBlocked = { !guard.evaluate(sensors.snapshot).allowsLocalInference },
        refundLocal = { guard.refund(it) },
        maxConnections = maxConnections
    ).also { it.start(5_000, true) }
    val connections: BoundedAsyncRunner get() = server.connections

    override fun close() = server.stop()
}

fun freePort(): Int = ServerSocket(0).use { it.localPort }

val testHttp: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .build()

data class HttpResult(val status: Int, val headers: okhttp3.Headers, val body: String) {
    val json: JSONObject get() = JSONObject(body)
}

fun httpPost(url: String, body: String, headers: Map<String, String> = emptyMap(), contentType: String = "application/json"): HttpResult {
    val b = Request.Builder().url(url).post(body.toRequestBody(contentType.toMediaType()))
    headers.forEach { (k, v) -> b.header(k, v) }
    testHttp.newCall(b.build()).execute().use { return HttpResult(it.code, it.headers, it.body?.string().orEmpty()) }
}

fun httpGet(url: String, headers: Map<String, String> = emptyMap()): HttpResult {
    val b = Request.Builder().url(url).get()
    headers.forEach { (k, v) -> b.header(k, v) }
    testHttp.newCall(b.build()).execute().use { return HttpResult(it.code, it.headers, it.body?.string().orEmpty()) }
}

/**
 * A LocalModel backed by a real ModelSlot, like LlmEngine, with a slow fake generation.
 * [started] counts generations that got the model; [completed] those that finished.
 */
class SlotModel(queueMs: Long, genMs: Long, @Volatile var workMs: Long) : LocalModel {
    val slot = ModelSlot<String>(closeModel = {}, queueTimeoutMs = queueMs, generationTimeoutMs = genMs)
    val running = AtomicInteger()
    val maxRunning = AtomicInteger()
    val started = AtomicInteger()
    val completed = AtomicInteger()
    override val isReady get() = slot.isLoaded
    override val isLoading get() = slot.isLoading
    override val loadError: String? = null
    override suspend fun generate(prompt: String): String = slot.run { name ->
        started.incrementAndGet()
        val now = running.incrementAndGet()
        maxRunning.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            kotlinx.coroutines.delay(workMs)
            completed.incrementAndGet()
            "$name: done"
        } finally {
            running.decrementAndGet()
        }
    }
}

fun slotModel(queueMs: Long, genMs: Long, workMs: Long) =
    SlotModel(queueMs, genMs, workMs).also { kotlinx.coroutines.runBlocking { it.slot.load { "model" } } }
