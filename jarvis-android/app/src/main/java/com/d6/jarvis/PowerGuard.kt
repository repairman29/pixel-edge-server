package com.d6.jarvis

import org.json.JSONArray
import org.json.JSONObject

/**
 * One reading of the device's power/thermal state. Any field may be null when Android doesn't
 * report it; nulls never trigger a guardrail (fail open: an unknown reading must not take the
 * assistant offline).
 *
 * @param thermalStatus PowerManager.THERMAL_STATUS_* (0 NONE .. 6 SHUTDOWN), API 29+.
 */
data class DeviceSnapshot(
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val batteryTempC: Double? = null,
    val thermalStatus: Int? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("battery_pct", batteryPct ?: JSONObject.NULL)
        put("charging", charging ?: JSONObject.NULL)
        put("battery_temp_c", batteryTempC ?: JSONObject.NULL)
        put("thermal_status", thermalStatus ?: JSONObject.NULL)
        put("thermal", thermalStatus?.let { ThermalStatus.name(it) } ?: JSONObject.NULL)
    }
}

/** Mirrors android.os.PowerManager.THERMAL_STATUS_* so this file stays Android-free. */
object ThermalStatus {
    const val NONE = 0
    const val LIGHT = 1
    const val MODERATE = 2
    const val SEVERE = 3
    const val CRITICAL = 4
    const val EMERGENCY = 5
    const val SHUTDOWN = 6

    private val names = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")
    fun name(status: Int): String = names.getOrElse(status) { "unknown($status)" }
}

/**
 * Thermal / battery guardrails for ON-DEVICE inference (the MediaPipe model), the main heat and
 * drain source on a 24/7 phone (see docs/APPLIANCE_DEPLOYMENT.md, section 3).
 *
 * Levels:
 *  - OK: no limits.
 *  - THROTTLE (warm: battery >= [Limits.throttleTempC] or thermal >= MODERATE): local inference
 *    still runs, but at most one generation per [Limits.throttleCooldownMs].
 *  - BLOCK (hot: battery >= [Limits.blockTempC] or thermal >= SEVERE; or battery <=
 *    [Limits.lowBatteryPct] and not charging): no local inference and no model loading. The
 *    gateway path (off the local model) keeps working.
 *
 * Hysteresis: a temperature block holds until the battery cools to [Limits.resumeTempC]; a low
 * battery block holds until charging or [Limits.resumeBatteryPct]. Without it the guard would
 * flap on/off around the threshold. Thread-safe.
 */
class PowerGuard(val limits: Limits = Limits()) {

    data class Limits(
        val throttleTempC: Double = 40.0,
        val blockTempC: Double = 45.0,
        val resumeTempC: Double = 42.0,
        val throttleThermal: Int = ThermalStatus.MODERATE,
        val blockThermal: Int = ThermalStatus.SEVERE,
        val lowBatteryPct: Int = 15,
        val resumeBatteryPct: Int = 20,
        val throttleCooldownMs: Long = 20_000L,
        val blockRetryAfterMs: Long = 60_000L
    ) {
        init {
            require(resumeTempC < blockTempC) { "resumeTempC must be below blockTempC" }
            require(throttleTempC <= blockTempC) { "throttleTempC must be <= blockTempC" }
            require(resumeBatteryPct >= lowBatteryPct) { "resumeBatteryPct must be >= lowBatteryPct" }
        }
    }

    enum class Level { OK, THROTTLE, BLOCK }

    data class Decision(val level: Level, val reasons: List<String>) {
        val allowsLocalInference: Boolean get() = level != Level.BLOCK
    }

    /**
     * [startedAtMs] / [previousStartMs]: the start this admission recorded and the one it
     * replaced, so [refund] can undo it when no generation actually ran.
     */
    data class Admission(
        val allowed: Boolean,
        val retryAfterMs: Long,
        val reason: String?,
        val startedAtMs: Long? = null,
        val previousStartMs: Long? = null
    )

    private var hotLatched = false
    private var lowBatteryLatched = false
    private var lastLocalStartMs: Long? = null

    @Volatile
    var lastDecision: Decision = Decision(Level.OK, emptyList())
        private set

    @Synchronized
    fun evaluate(s: DeviceSnapshot): Decision {
        val block = mutableListOf<String>()
        val throttle = mutableListOf<String>()

        val t = s.batteryTempC
        hotLatched = when {
            t == null -> false
            t >= limits.blockTempC -> true
            hotLatched && t > limits.resumeTempC -> true
            else -> false
        }
        if (hotLatched) block += "battery temperature ${fmt(t)}°C (blocks at ${fmt(limits.blockTempC)}, resumes at ${fmt(limits.resumeTempC)})"
        else if (t != null && t >= limits.throttleTempC) throttle += "battery temperature ${fmt(t)}°C"

        s.thermalStatus?.let { st ->
            if (st >= limits.blockThermal) block += "thermal status ${ThermalStatus.name(st)}"
            else if (st >= limits.throttleThermal) throttle += "thermal status ${ThermalStatus.name(st)}"
        }

        val pct = s.batteryPct
        lowBatteryLatched = when {
            pct == null || s.charging == null || s.charging -> false
            pct <= limits.lowBatteryPct -> true
            lowBatteryLatched && pct < limits.resumeBatteryPct -> true
            else -> false
        }
        if (lowBatteryLatched) block += "battery $pct% and not charging"

        val d = when {
            block.isNotEmpty() -> Decision(Level.BLOCK, block)
            throttle.isNotEmpty() -> Decision(Level.THROTTLE, throttle)
            else -> Decision(Level.OK, emptyList())
        }
        lastDecision = d
        return d
    }

    /**
     * May a local generation start now? Records the start when allowed (for the throttle
     * cooldown). [nowMs] is the caller's clock.
     */
    @Synchronized
    fun admit(s: DeviceSnapshot, nowMs: Long): Admission {
        val d = evaluate(s)
        return when (d.level) {
            Level.BLOCK -> Admission(false, limits.blockRetryAfterMs, "Local inference paused: ${d.reasons.joinToString("; ")}")
            Level.THROTTLE -> {
                val last = lastLocalStartMs
                val wait = if (last == null) 0L else limits.throttleCooldownMs - (nowMs - last)
                if (wait > 0) {
                    Admission(false, wait, "Local inference throttled (${d.reasons.joinToString("; ")}); next slot in ${(wait + 999) / 1000}s")
                } else {
                    record(nowMs)
                }
            }
            Level.OK -> record(nowMs)
        }
    }

    private fun record(nowMs: Long): Admission {
        val previous = lastLocalStartMs
        lastLocalStartMs = nowMs
        return Admission(true, 0L, null, startedAtMs = nowMs, previousStartMs = previous)
    }

    /**
     * Gives back an allowed admission whose generation never started (the model was busy with
     * another request, not loaded, or failed before running). Without this, under throttle a
     * request refused as busy still used up the cooldown, and the next one was refused for
     * another 20 s although nothing had run. A no-op once a later admission has been recorded.
     */
    @Synchronized
    fun refund(a: Admission) {
        if (a.allowed && a.startedAtMs != null && lastLocalStartMs == a.startedAtMs) {
            lastLocalStartMs = a.previousStartMs
        }
    }

    fun toJson(d: Decision = lastDecision): JSONObject = JSONObject().apply {
        put("level", d.level.name.lowercase())
        put("local_inference_allowed", d.allowsLocalInference)
        put("reasons", JSONArray(d.reasons))
        put("limits", JSONObject().apply {
            put("throttle_temp_c", limits.throttleTempC)
            put("block_temp_c", limits.blockTempC)
            put("resume_temp_c", limits.resumeTempC)
            put("low_battery_pct", limits.lowBatteryPct)
            put("throttle_cooldown_ms", limits.throttleCooldownMs)
        })
    }

    companion object {
        /** HTTP Retry-After value: whole seconds, rounded up, at least 1. */
        fun retryAfterSeconds(ms: Long): Long = maxOf(1L, (ms + 999) / 1000)
    }

    private fun fmt(v: Double?) = if (v == null) "?" else String.format(java.util.Locale.US, "%.1f", v)
}
