package com.orion.emu.hud

/**
 * The times of the game's recent frames. Frames arrive on the X server's thread, readings are taken on the UI thread.
 */
class FrameStats(private val capacity: Int = 1200) {

    data class Reading(
        /** Frames per second over the last second. */
        val fps: Float,
        /** The mean of the slowest 1% of frames of the last ten seconds, as frames per second. */
        val low: Float,
        /** The most recent frame times in milliseconds, oldest first. */
        val times: FloatArray,
    )

    private val stamps = LongArray(capacity)
    private var next = 0
    private var count = 0

    @Synchronized
    fun frame(nanos: Long) {
        stamps[next] = nanos
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    @Synchronized
    fun clear() {
        next = 0
        count = 0
    }

    /** Null until two frames have been seen within the last second: a game that stands still has no frame rate. */
    @Synchronized
    fun read(now: Long, graph: Int = 60): Reading? {
        if (count < 2) return null
        fun stamp(back: Int) = stamps[(next - 1 - back + capacity * 2) % capacity]
        var recent = 0
        while (recent < count && now - stamp(recent) <= SECOND) recent++
        if (recent < 2) return null
        // frames per second from the span the frames cover, so that a half-filled second does not read low
        val span = stamp(0) - stamp(recent - 1)
        // a long wait since the newest frame counts against the rate
        val stalled = (now - stamp(0) - span / (recent - 1)).coerceAtLeast(0)
        val fps = (recent - 1) * SECOND.toFloat() / (span + stalled).coerceAtLeast(1)

        var window = 1
        while (window < count && now - stamp(window) <= 10 * SECOND) window++
        val durations = FloatArray(window - 1) { (stamp(it) - stamp(it + 1)) / 1_000_000f }
        val times = FloatArray(minOf(graph, durations.size)) { durations[minOf(graph, durations.size) - 1 - it] }
        durations.sort()
        val slowest = maxOf(1, durations.size / 100)
        var sum = 0f
        for (i in durations.size - slowest until durations.size) sum += durations[i]
        val low = if (sum > 0f) 1000f * slowest / sum else fps
        return Reading(fps, low, times)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
