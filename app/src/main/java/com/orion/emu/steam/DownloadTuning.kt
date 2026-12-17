package com.orion.emu.steam

/**
 * How many pieces of a game may be on their way at once, and how many threads unpack them.
 *
 * Both are set from what the phone can hold, never from a fixed number: a piece in flight holds its packed and its
 * unpacked bytes and some working room, and every unpacking thread keeps an 8 MiB window of JavaSteam's decompressor
 * for as long as it lives. Too many of either ran phones out of memory (beta.1); too few leaves the line unused.
 */
internal class DownloadLimits(
    /** Threads that unpack and check pieces. */
    val unpackers: Int,
    /** The most pieces that may ever be in flight: what the memory allows. */
    val most: Int,
    /** The fewest, which a struggling phone is held to. */
    val least: Int,
    /** Where a download begins before it finds out how much more the line and the phone take. */
    val start: Int,
) {
    companion object {
        private const val MIB = 1024L * 1024L
        /** The decompressor's window, kept by each unpacking thread. */
        private const val WINDOW = 8 * MIB
        /** Packed bytes, unpacked bytes and what JavaSteam and the connection hold besides, in pieces' sizes. */
        private const val COPIES = 3

        /** [heap] is the most the app may use, [cores] the processors, [piece] the largest piece of this game, unpacked. */
        fun of(heap: Long, cores: Int, piece: Int): DownloadLimits {
            val unpackers = when {
                heap < 192 * MIB || cores < 4 -> 1
                cores < 8 -> 2
                else -> 3
            }
            // a fifth of the heap is the downloader's to use; the app's own screens and the game list need the rest
            val room = (heap / 5 - unpackers * WINDOW).coerceAtLeast(12 * MIB)
            val each = COPIES * maxOf(piece.toLong(), MIB)
            val most = (room / each).toInt().coerceIn(4, 32)
            val least = 2
            return DownloadLimits(unpackers, most, least, minOf(6, most))
        }
    }
}

/**
 * Finds by trying how many pieces the line and the phone carry at once.
 *
 * Every few seconds it is told how many bytes arrived, whether pieces failed, and whether memory is nearly full. It
 * adds pieces while that makes the line deliver more, takes the last addition back when it did not, and backs off
 * at once when pieces fail or memory runs short. A fast line on a big phone climbs to the most memory allows; a slow
 * one stays where adding more no longer helps.
 */
internal class Tuner(private val limits: DownloadLimits) {
    /** How many pieces may be in flight now. */
    var target = limits.start
        private set

    private var lastRate = 0L
    private var lastRaise = 0
    private var ceiling = limits.most
    private var hold = 0
    private var steady = 0

    /** [rate]: bytes that arrived a second since the last call; [trouble]: pieces that failed since; [pressure]: memory nearly full. */
    fun step(rate: Long, trouble: Int, pressure: Boolean): Int {
        if (pressure || trouble > 0) {
            val cut = if (pressure) target / 4 else maxOf(1, target / 4)
            target = maxOf(limits.least, target - maxOf(1, cut))
            // what failed is not to be tried again at once, and what ran out of memory not at this size
            if (pressure) ceiling = maxOf(limits.least, target)
            hold = if (pressure) 6 else 2
            lastRaise = 0
            lastRate = rate
            steady = 0
            return target
        }
        if (hold > 0) {
            hold--
            lastRate = rate
            return target
        }
        if (lastRaise > 0 && rate < lastRate + lastRate / 12) {
            // the last addition brought nothing: the line or the phone is the limit here
            target = maxOf(limits.least, target - lastRaise)
            ceiling = target
            lastRaise = 0
            steady = 0
            lastRate = maxOf(lastRate, rate)
            return target
        }
        val room = minOf(ceiling, limits.most) - target
        if (room > 0 && rate > 0) {
            val raise = minOf(room, maxOf(2, target / 4))
            target += raise
            lastRaise = raise
            steady = 0
        } else {
            lastRaise = 0
            // the limit found may have moved (a better line, a quieter phone): try a little more now and then
            if (++steady >= 15 && ceiling < limits.most) {
                ceiling = minOf(limits.most, ceiling + 2)
                steady = 0
            }
        }
        lastRate = rate
        return target
    }
}
