package com.orion.emu.steam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadTuningTest {
    private val mib = 1024L * 1024L

    @Test
    fun aBigPhoneIsAllowedMoreThanASmallOne() {
        val big = DownloadLimits.of(512 * mib, 8, 1024 * 1024)
        val small = DownloadLimits.of(128 * mib, 2, 1024 * 1024)
        assertTrue(big.most > small.most)
        assertTrue(big.unpackers > small.unpackers)
        assertEquals(1, small.unpackers)
    }

    @Test
    fun whatIsAllowedStaysInsideTheHeap() {
        for (heap in listOf(64L, 128L, 192L, 256L, 384L, 512L, 1024L)) for (cores in listOf(2, 4, 8)) for (piece in listOf(0, 1 shl 20, 2 shl 20)) {
            val limits = DownloadLimits.of(heap * mib, cores, piece)
            assertTrue(limits.most in 4..32)
            assertTrue(limits.least <= limits.start && limits.start <= limits.most)
            // pieces in flight and the unpackers' windows together stay within a third of the heap, the floor of a tiny heap aside
            val worst = limits.most * 3L * maxOf(piece.toLong(), mib) + limits.unpackers * 8 * mib
            assertTrue("heap $heap cores $cores piece $piece uses $worst", worst <= heap * mib / 3 || limits.most == 4)
        }
    }

    @Test
    fun itClimbsWhileTheLineDeliversMore() {
        val tuner = Tuner(DownloadLimits(2, 24, 2, 6))
        var rate = 10_000_000L
        var last = tuner.target
        repeat(6) {
            val now = tuner.step(rate, 0, false)
            assertTrue(now >= last)
            last = now
            rate += rate / 2
        }
        assertTrue(last > 6)
        assertTrue(last <= 24)
    }

    @Test
    fun itStopsWhereMoreBringsNothing() {
        val tuner = Tuner(DownloadLimits(2, 32, 2, 6))
        // the line carries 20 MB/s however many pieces are asked for
        repeat(10) { tuner.step(20_000_000L, 0, false) }
        // from here it stays at what it found, apart from a probe of two more now and then that is taken back at once
        val seen = (1..120).map { tuner.step(20_000_000L, 0, false) }
        assertTrue("went up to ${seen.max()}", seen.max() <= 8)
        assertTrue(seen.count { it > 6 } <= 16)
    }

    @Test
    fun failedPiecesTakeSomeAwayAndItWaitsBeforeTryingAgain() {
        val tuner = Tuner(DownloadLimits(2, 24, 2, 12))
        val cut = tuner.step(10_000_000L, 3, false)
        assertTrue(cut < 12)
        assertEquals(cut, tuner.step(10_000_000L, 0, false))
        assertEquals(cut, tuner.step(10_000_000L, 0, false))
    }

    @Test
    fun memoryPressureCutsHarderAndKeepsItFromGoingBackUp() {
        val tuner = Tuner(DownloadLimits(2, 24, 2, 16))
        val cut = tuner.step(10_000_000L, 0, true)
        assertTrue(cut <= 12)
        repeat(6) { assertEquals(cut, tuner.step(30_000_000L, 0, false)) }
        // it does not climb past where it ran short
        repeat(10) { tuner.step(30_000_000L + it * 5_000_000L, 0, false) }
        assertTrue(tuner.target <= cut)
    }

    @Test
    fun itNeverGoesBelowTheLeastOrAboveTheMost() {
        val tuner = Tuner(DownloadLimits(1, 8, 2, 4))
        repeat(20) { assertTrue(tuner.step(1_000_000L, 5, true) >= 2) }
        val fast = Tuner(DownloadLimits(1, 8, 2, 4))
        var rate = 1_000_000L
        repeat(40) {
            assertTrue(fast.step(rate, 0, false) <= 8)
            rate *= 2
        }
    }

    @Test
    fun aStalledLineIsNotAnExcuseForMorePieces() {
        val tuner = Tuner(DownloadLimits(2, 24, 2, 6))
        repeat(5) { assertEquals(6, tuner.step(0L, 0, false)) }
    }
}
