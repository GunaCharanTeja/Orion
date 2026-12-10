package com.orion.emu.hud

import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * The share of the processor that this app's own processes use: Wine, the emulator, the game and the app. The system-wide
 * figure is closed to apps, but a process may read the times of every process of its own user.
 */
class ProcessCpu {

    private val ticksPerSecond = Os.sysconf(OsConstants._SC_CLK_TCK)
    private val cores = Os.sysconf(OsConstants._SC_NPROCESSORS_CONF)
    private var pids = emptyList<Int>()
    private var scannedAt = 0L
    private var before = emptyMap<Int, Long>()
    private var sampledAt = 0L

    /** Percent of all cores since the previous call; null on the first one. */
    fun read(now: Long = System.nanoTime()): Int? {
        if (ticksPerSecond <= 0 || cores <= 0) return null
        // new game processes appear now and then; listing /proc each time is not needed
        if (pids.isEmpty() || now - scannedAt > 5_000_000_000L) {
            pids = File("/proc").list()?.mapNotNull(String::toIntOrNull)?.filter { ticks(it) != null }.orEmpty()
            scannedAt = now
        }
        val current = HashMap<Int, Long>()
        for (pid in pids) ticks(pid)?.let { current[pid] = it }
        if (current.isEmpty()) return null
        val used = current.entries.sumOf { (pid, value) -> before[pid]?.let { (value - it).coerceAtLeast(0) } ?: 0L }
        val seconds = (now - sampledAt) / 1e9
        val first = sampledAt == 0L
        before = current
        sampledAt = now
        if (first || seconds <= 0) return null
        return Math.round(used * 100.0 / (seconds * ticksPerSecond * cores)).toInt().coerceIn(0, 100)
    }

    private fun ticks(pid: Int): Long? = try {
        File("/proc/$pid/stat").bufferedReader().use { it.readLine() }?.let(::parseTicks)
    } catch (_: Exception) {
        null
    }

    companion object {
        /** utime plus stime of a /proc/pid/stat line; the process name may hold spaces and brackets. */
        fun parseTicks(line: String): Long? {
            val fields = line.substring(line.lastIndexOf(')') + 1).trim().split(' ')
            val user = fields.getOrNull(11)?.toLongOrNull() ?: return null
            val system = fields.getOrNull(12)?.toLongOrNull() ?: return null
            return user + system
        }
    }
}
