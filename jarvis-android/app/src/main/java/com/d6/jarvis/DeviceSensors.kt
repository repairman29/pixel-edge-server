package com.d6.jarvis

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log

/**
 * Reads battery level, charging state, battery temperature (the most reliable phone-wide heat
 * signal an app can read) and PowerManager's thermal status. No permission needed: the battery
 * broadcast is sticky, so registering a null receiver just returns the last value.
 */
class DeviceSensors(private val context: Context) {
    private val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    fun read(): DeviceSnapshot {
        val battery: Intent? = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) {
            Log.w("DeviceSensors", "battery read failed: ${e.message}")
            null
        }
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        val tenthsC = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE

        return DeviceSnapshot(
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = when {
                battery == null -> null
                plugged > 0 -> true
                status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL -> true
                status == -1 && plugged == -1 -> null
                else -> false
            },
            batteryTempC = if (tenthsC == Int.MIN_VALUE) null else tenthsC / 10.0,
            thermalStatus = try { pm.currentThermalStatus } catch (e: Exception) { null }
        )
    }
}
