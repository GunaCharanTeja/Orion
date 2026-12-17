package com.orion.emu.hud

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * What the battery says, read in every way a phone is known to give it, for the HUD and the power page. Phones disagree on almost everything here: the
 * current comes in microamperes or milliamperes and with either sign, the framework's voltage can be in millivolts, volts, microvolts or plain wrong
 * (one OPPO says 3), and the sysfs nodes are closed to apps on most. So every part has several sources and a value that cannot be a battery's is
 * dropped, never shown. Used from one thread.
 */
class BatteryPower(context: Context) {

    data class Reading(
        val charging: Boolean,
        val percent: Int?,
        val celsius: Float?,
        /** What leaves the battery, in watts; null while charging or when this phone gives nothing to work it out from. */
        val watts: Float?,
        /** The energy left in the battery in watt-hours, null when the phone does not tell the charge. */
        val whLeft: Double?,
        /** Which readings the watts came from, for the log: "current+voltage", "power_now", "charge counter". */
        val source: String,
    )

    private val app = context.applicationContext
    private val battery = app.getSystemService(BatteryManager::class.java)

    // the charge counter over time, for a phone whose current is closed: the drop in charge over the time it took is the current
    private val counterAt = LongArray(COUNTER_KEEP)
    private val counterUah = LongArray(COUNTER_KEEP)
    private var counterCount = 0
    private var lastSource = ""
    private var lastWatts: Float? = null

    fun read(): Reading {
        val status: Intent? = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        val tenths = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val celsius = if (tenths != Int.MIN_VALUE && tenths in 1..1500) tenths / 10f else null
        val plugged = (status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val state = status?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN) ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val charging = plugged || state == BatteryManager.BATTERY_STATUS_CHARGING || (state == BatteryManager.BATTERY_STATUS_UNKNOWN && supplyOnline())
        val volts = volts(status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0, percent)
        val counter = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).takeIf { it > 0 && it != Long.MIN_VALUE }
        val whLeft = counter?.let { it / 1_000_000.0 * volts }
        var watts: Float? = null
        var source = ""
        if (!charging) {
            val amperes = amperes()
            if (amperes != null) {
                watts = (amperes * volts).toFloat()
                source = "current+voltage"
            } else {
                val microwatts = firstNumber(POWER_NODES)
                if (microwatts != null && microwatts != 0L) {
                    watts = (Math.abs(microwatts) / 1_000_000.0).toFloat()
                    source = "power_now"
                } else if (counter != null) {
                    fromCounter(counter)?.let {
                        watts = (it * volts).toFloat()
                        source = "charge counter"
                    }
                }
            }
            watts = watts?.takeIf { it in 0.05f..60f }
            if (watts == null) source = ""
        } else {
            counterCount = 0
        }
        // a read that fails now and then keeps the value before it; a source that was never there gives null
        if (watts != null) lastWatts = watts else if (charging) lastWatts = null
        if (source != lastSource) {
            lastSource = source
            Log.i(TAG, "power from ${source.ifEmpty { "nothing" }}, ${"%.2f".format(Locale.US, volts)} V, charging $charging")
        }
        return Reading(charging, percent, celsius, if (charging) null else watts ?: lastWatts, whLeft, source)
    }

    /** The battery's current in amperes, whatever it was reported in; null when no source gives one. */
    private fun amperes(): Double? {
        val raw = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Long.MIN_VALUE && it != 0L }
            ?: firstNumber(CURRENT_NODES)?.takeIf { it != 0L }
            ?: return null
        val magnitude = Math.abs(raw)
        // microamperes by the book; a phone that gives milliamperes gives a number a game's draw cannot be as microamperes (under 20 mA)
        return if (magnitude < 20_000) magnitude / 1000.0 else magnitude / 1_000_000.0
    }

    /**
     * The battery's voltage in volts. The broadcast is in millivolts by the book; some phones give volts (3), or microvolts, or nothing. A value
     * that is no battery's goes to the sysfs node, and past that to what the charge level says of a lithium cell.
     */
    private fun volts(broadcast: Int, percent: Int?): Double {
        fun fit(raw: Long): Double? {
            val volts = when {
                raw >= 100_000 -> raw / 1_000_000.0
                raw >= 2_000 -> raw / 1000.0
                else -> return null
            }
            return volts.takeIf { it in 2.5..5.5 }
        }
        fit(broadcast.toLong())?.let { return it }
        firstNumber(VOLTAGE_NODES)?.let(::fit)?.let { return it }
        // a lithium cell between empty and full
        return 3.5 + 0.7 * ((percent ?: 50).coerceIn(0, 100) / 100.0)
    }

    private fun fromCounter(microampHours: Long): Double? {
        val now = SystemClock.elapsedRealtime()
        if (counterCount == COUNTER_KEEP) {
            System.arraycopy(counterAt, 1, counterAt, 0, COUNTER_KEEP - 1)
            System.arraycopy(counterUah, 1, counterUah, 0, COUNTER_KEEP - 1)
            counterCount--
        }
        if (counterCount > 0 && counterUah[counterCount - 1] == microampHours) {
            // the counter moves in coarse steps: only the first time it showed a value counts as when it was
        } else {
            counterAt[counterCount] = now
            counterUah[counterCount] = microampHours
            counterCount++
        }
        if (counterCount < 2) return null
        val seconds = (counterAt[counterCount - 1] - counterAt[0]) / 1000.0
        val drop = counterUah[0] - counterUah[counterCount - 1]
        if (seconds < COUNTER_SECONDS || drop <= 0) return null
        // microampere-hours to microampere-seconds, over the seconds, in amperes
        return drop * 3600.0 / seconds / 1_000_000.0
    }

    private fun supplyOnline(): Boolean {
        val supplies = File("/sys/class/power_supply").listFiles() ?: return false
        return supplies.any { number(File(it, "online").path) == 1L && !it.name.equals("battery", true) }
    }

    private fun firstNumber(paths: Array<String>): Long? = paths.firstNotNullOfOrNull(::number)

    private fun number(path: String): Long? = try {
        File(path).bufferedReader().use { it.readLine() }?.trim()?.toLongOrNull()
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val TAG = "OrionPower"
        const val COUNTER_KEEP = 24
        const val COUNTER_SECONDS = 20.0
        val CURRENT_NODES = arrayOf(
            "/sys/class/power_supply/battery/current_now",
            "/sys/class/power_supply/bms/current_now",
            "/sys/class/power_supply/main/current_now",
        )
        val VOLTAGE_NODES = arrayOf(
            "/sys/class/power_supply/battery/voltage_now",
            "/sys/class/power_supply/bms/voltage_now",
            "/sys/class/power_supply/main/voltage_now",
        )
        val POWER_NODES = arrayOf(
            "/sys/class/power_supply/battery/power_now",
            "/sys/class/power_supply/bms/power_now",
            "/sys/class/power_supply/main/power_now",
        )
    }
}
