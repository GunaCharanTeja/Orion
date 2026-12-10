package com.orion.emu.hud

/**
 * GPU load and clock from Mali's own hardware counters through /dev/mali0, as in WinlatorMali. It works without root on
 * phones that block every sysfs GPU node from apps. CSF GPUs only (G310 and newer): older job-manager kernels have
 * rebooted phones when their counters were read. Not thread-safe: one thread opens, reads and closes.
 *
 * The GPU changes its clock many times a second and load is counted against the clock, so [slice] is called about ten
 * times a second and [read] gives the mean of the slices since the last read.
 */
class MaliGpuCounters {

    data class Sample(val load: Int?, val mhz: Int?, val maxMhz: Int?)

    private var handle = 0L
    private var unavailable = false
    private var worked = false
    private var failures = 0
    private val values = IntArray(3)

    private var loads = 0
    private var loadSum = 0
    private var mhz = 0
    private var maxMhz = 0
    // what was last seen: a GPU that stood idle through a whole period shows no clock of its own
    private var lastLoad: Int? = null
    private var lastMhz: Int? = null

    /** Null when this phone's GPU cannot be read this way. A value that could not be read anew is the last one. */
    fun read(): Sample? {
        if (loads == 0) slice()
        if (unavailable) return null
        if (loads > 0) lastLoad = (loadSum + loads / 2) / loads
        if (mhz > 0) lastMhz = mhz
        loads = 0
        loadSum = 0
        mhz = 0
        return Sample(lastLoad, lastMhz, maxMhz.takeIf { it > 0 })
    }

    fun slice() {
        if (unavailable) return
        try {
            if (handle == 0L) {
                System.loadLibrary("orion")
                handle = nativeOpen()
            }
            if (handle != 0L && nativeSample(handle, values)) {
                if (values[0] >= 0) {
                    loadSum += values[0]
                    loads++
                }
                // the highest clock of the period: the one the work ran at
                mhz = maxOf(mhz, values[1])
                maxMhz = values[2]
                worked = true
                failures = 0
                return
            }
        } catch (_: UnsatisfiedLinkError) {
            worked = false
        }
        close()
        // counters that never answered are not there; ones that did may have stumbled, and are opened again
        if (!worked || ++failures >= GIVE_UP) unavailable = true
    }

    fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private companion object {
        const val GIVE_UP = 20

        @JvmStatic
        private external fun nativeOpen(): Long

        @JvmStatic
        private external fun nativeSample(handle: Long, out: IntArray): Boolean

        @JvmStatic
        private external fun nativeClose(handle: Long)
    }
}
