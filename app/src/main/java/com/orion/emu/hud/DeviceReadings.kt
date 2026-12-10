package com.orion.emu.hud

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File

/**
 * What an app is allowed to know about the phone while a game runs. A value the phone does not give is null; nothing is
 * estimated in its place, and one that was read once stays until it is read anew. Not thread-safe: use from one thread,
 * and [close] it there.
 */
class DeviceReadings(private val context: Context) {

    data class Reading(
        /** The share of all cores used by this app's processes, the game among them. */
        val cpuLoad: Int?,
        /** The mean clock of all processor cores, in MHz, and their mean highest clock. */
        val cpuMhz: Int?,
        val cpuMaxMhz: Int?,
        /** GPU busy percent and clock: from Mali's hardware counters, or a sysfs node where the phone allows one. */
        val gpuLoad: Int?,
        val gpuMhz: Int?,
        val gpuMaxMhz: Int?,
        val ramUsed: Long,
        val ramTotal: Long,
        val batteryPercent: Int?,
        val batteryCelsius: Float?,
        /** What leaves the battery, in watts; null while charging. */
        val watts: Float?,
        val charging: Boolean,
        /** Android's thermal status, 0 (none) to 6 (shutdown). */
        val thermal: Int,
        /** Whether this phone tells the GPU's load and clock at all, even while a value is still to come. */
        val gpuReadable: Boolean,
        val gpuClockReadable: Boolean,
    )

    private val activities = context.getSystemService(ActivityManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val cores = Runtime.getRuntime().availableProcessors()
    private val cpuMax: Int? = mean((0 until cores).mapNotNull { number("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq") })
    private val gpuNode: File? by lazy { GPU_NODES.map(::File).firstOrNull { percent(it) != null } }
    private val mali = MaliGpuCounters()
    private val processes = ProcessCpu()

    private var lastGpuLoad: Int? = null
    private var lastCpuLoad: Int? = null
    private var lastCpuMhz: Int? = null
    private var lastCelsius: Float? = null
    private var lastPercent: Int? = null
    private var lastWatts: Float? = null

    fun read(): Reading {
        val memory = ActivityManager.MemoryInfo().also(activities::getMemoryInfo)
        val status: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val tenths = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val plugged = (status?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val millivolts = status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val current = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val counters = mali.read()
        // a read that fails now and then keeps the value before it, so that nothing blinks in and out of the HUD
        lastGpuLoad = (if (counters != null) counters.load else gpuNode?.let(::percent)) ?: lastGpuLoad
        lastCpuLoad = processes.read() ?: lastCpuLoad
        lastCpuMhz = mean((0 until cores).mapNotNull { number("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq") }) ?: lastCpuMhz
        lastCelsius = if (tenths != Int.MIN_VALUE) tenths / 10f else lastCelsius
        lastPercent = if (level >= 0 && scale > 0) level * 100 / scale else lastPercent
        lastWatts = if (plugged) null else watts(current, millivolts) ?: lastWatts
        return Reading(
            cpuLoad = lastCpuLoad,
            cpuMhz = lastCpuMhz,
            cpuMaxMhz = cpuMax,
            gpuLoad = lastGpuLoad,
            gpuMhz = counters?.mhz,
            gpuMaxMhz = counters?.maxMhz,
            ramUsed = memory.totalMem - memory.availMem,
            ramTotal = memory.totalMem,
            batteryPercent = lastPercent,
            batteryCelsius = lastCelsius,
            watts = lastWatts,
            charging = plugged,
            thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else 0,
            gpuReadable = counters != null || gpuNode != null,
            gpuClockReadable = counters != null,
        )
    }

    /** Between two reads, about ten times a second: the GPU's load has to be sampled that often. */
    fun slice() = mali.slice()

    fun close() = mali.close()

    private fun number(path: String): Long? = try {
        File(path).bufferedReader().use { it.readLine() }?.trim()?.toLongOrNull()
    } catch (_: Exception) {
        null
    }

    private fun mean(kilohertz: List<Long>): Int? = if (kilohertz.isEmpty()) null else (kilohertz.sum() / kilohertz.size / 1000).toInt()

    private fun percent(node: File): Int? = try {
        val text = node.bufferedReader().use { it.readLine() }.orEmpty()
        Regex("""\d+""").find(text)?.value?.toIntOrNull()?.takeIf { it in 0..100 }
    } catch (_: Exception) {
        null
    }

    companion object {
        /** The highest clock of each processor core in MHz, in the order Linux numbers them; null where it is hidden. */
        fun coreCeilings(): List<Int?> = (0 until Runtime.getRuntime().availableProcessors()).map { core ->
            runCatching { File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toInt() / 1000 }.getOrNull()
        }

        // nodes that hold a busy percentage on the drivers that expose one
        private val GPU_NODES = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/misc/mali0/device/utilization",
            "/sys/class/misc/mali0/device/utilisation",
            "/sys/kernel/gpu/gpu_busy",
            "/sys/kernel/ged/hal/gpu_utilization",
        )

        /** The battery current is documented in microamperes; some phones report milliamperes. Its sign differs too. */
        fun watts(current: Int, millivolts: Int): Float? {
            if (current == Int.MIN_VALUE || current == 0 || millivolts <= 0) return null
            var amperes = Math.abs(current.toLong()) / 1_000_000f
            // a phone that runs a game does not draw less than 20 mA: such a value was in milliamperes
            if (amperes < 0.02f) amperes *= 1000f
            val watts = amperes * millivolts / 1000f
            return watts.takeIf { it in 0.05f..60f }
        }
    }
}
