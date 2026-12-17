package com.orion.emu.hud

import java.io.File

/**
 * GPU load on Adreno phones that hide the kgsl sysfs nodes from apps: the share of a millisecond-by-millisecond look at the GPU's
 * work stamps (kgsl_busy.cpp) in which it had work. Opened only where /dev/kgsl-3d0 is, and only when nothing else gave a load.
 * Gives nothing until the stamps are seen to move, so a phone whose kernel lays them out differently shows no number rather than a wrong one.
 * Not thread-safe: one thread opens, reads and closes.
 */
class KgslBusy {

    private var handle = 0L
    private var unavailable = !File("/dev/kgsl-3d0").exists()
    private var lastBusy = 0L
    private var lastSamples = 0L
    private var seenMoves = false
    private val values = LongArray(3)

    /** True once the GPU's stamps were seen to move: this phone's load can be told this way. */
    val usable: Boolean get() = seenMoves

    /** The load since the last read, or null when it cannot be told. */
    fun read(): Int? {
        if (unavailable) return null
        try {
            if (handle == 0L) {
                System.loadLibrary("orion")
                handle = nativeOpen()
                if (handle == 0L) {
                    unavailable = true
                    return null
                }
            }
            if (!nativeRead(handle, values)) return null
        } catch (_: UnsatisfiedLinkError) {
            unavailable = true
            return null
        }
        val busy = values[0] - lastBusy
        val samples = values[1] - lastSamples
        lastBusy = values[0]
        lastSamples = values[1]
        if (values[2] > 0) seenMoves = true
        if (!seenMoves || samples <= 0) return null
        return (busy * 100 / samples).toInt().coerceIn(0, 100)
    }

    fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
        lastBusy = 0
        lastSamples = 0
    }

    private companion object {
        @JvmStatic
        private external fun nativeOpen(): Long

        @JvmStatic
        private external fun nativeRead(handle: Long, out: LongArray): Boolean

        @JvmStatic
        private external fun nativeClose(handle: Long)
    }
}
