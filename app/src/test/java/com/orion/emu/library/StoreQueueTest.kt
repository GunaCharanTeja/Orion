package com.orion.emu.library

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreQueueTest {
    private val second = 1_000_000_000L

    @Test fun paceTellsSpeedAndTimeLeft() {
        val pace = StoreQueue.Pace()
        // 10 MB a second for five seconds out of 100 MB
        for (s in 0..5) pace.feed(s * 10_000_000L, 100_000_000L, s * second)
        assertEquals(10_000_000L, pace.speed)
        assertEquals(5L, pace.left)
    }

    @Test fun paceIsSilentUntilItHasTwoSamples() {
        val pace = StoreQueue.Pace()
        pace.feed(5, 100, 0)
        assertEquals(0L, pace.speed); assertEquals(0L, pace.left)
    }

    @Test fun paceStartsOverWhenTheCountGoesBack() {
        val pace = StoreQueue.Pace()
        for (s in 0..3) pace.feed(s * 1_000L, 10_000L, s * second)
        pace.feed(0, 10_000L, 4 * second)   // a new try counted from nothing
        assertEquals(0L, pace.speed)
        pace.feed(2_000, 10_000L, 5 * second)
        assertEquals(2_000L, pace.speed)
        assertEquals(4L, pace.left)
    }

    @Test fun onlyTheConnectionIsWorthWaitingFor() {
        assertTrue(StoreQueue.passing(java.net.SocketTimeoutException("timeout")))
        assertTrue(StoreQueue.passing(IOException("Epic answered 503")))
        assertFalse(StoreQueue.passing(StoreQueue.Hopeless("Not enough space")))
        assertFalse(StoreQueue.passing(IOException("write failed: ENOSPC (No space left on device)")))
        assertFalse(StoreQueue.passing(IllegalStateException("bug")))
    }

    private val quick = longArrayOf(1, 1, 1)

    private suspend fun run(
        verify: Boolean = false, hopeless: (Throwable) -> Boolean = { false }, done: () -> Long = { 0 }, stopped: () -> Boolean = { false },
        waited: MutableList<String> = ArrayList(), attempt: suspend (Boolean, () -> Unit) -> Unit,
    ) = StoreQueue.retrying(
        verify, done, stopped, { IllegalStateException("stopped") }, hopeless, { waited += "offline" }, { waited += "network" }, quick, attempt,
    )

    @Test fun aDroppedConnectionIsWaitedForAndTriedAgain() = runBlocking {
        var calls = 0
        val waited = ArrayList<String>()
        run(waited = waited) { _, _ -> if (++calls < 3) throw IOException("reset") }
        assertEquals(3, calls)
        assertEquals(listOf("offline", "network", "offline", "network"), waited)
    }

    @Test fun theEndOfTheWaitsEndsItWithTheFailure() = runBlocking {
        var calls = 0
        try { run { _, _ -> calls++; throw IOException("down") }; org.junit.Assert.fail() } catch (e: IOException) { assertEquals("down", e.message) }
        assertEquals(1 + quick.size, calls)
    }

    @Test fun progressStartsTheWaitsOver() = runBlocking {
        var calls = 0
        var done = 0L
        // fails ten times but moves each time: never given up on
        run(done = { done }) { _, _ -> done += 10; if (++calls < 10) throw IOException("slow line") }
        assertEquals(10, calls)
    }

    @Test fun whatIsHopelessIsNotRetried() = runBlocking {
        var calls = 0
        try { run(hopeless = { it is IllegalArgumentException }) { _, _ -> calls++; throw IllegalArgumentException("no") }; org.junit.Assert.fail() } catch (e: IllegalArgumentException) { }
        assertEquals(1, calls)
        try { run { _, _ -> calls++; throw StoreQueue.Hopeless("room") }; org.junit.Assert.fail() } catch (e: StoreQueue.Hopeless) { }
        assertEquals(2, calls)
    }

    @Test fun aCheckIsOnlyAskedForUntilFilesAreTouched() = runBlocking {
        val asked = ArrayList<Boolean>()
        var calls = 0
        run(verify = true) { verify, began -> asked += verify; if (++calls == 1) throw IOException("before the files") ; if (calls == 2) { began(); throw IOException("after") } }
        assertEquals(listOf(true, true, false), asked)
    }

    @Test fun aPauseWhileWaitingEndsIt() = runBlocking {
        var stop = false
        try { run(stopped = { stop }) { _, _ -> stop = true; throw IOException("drop") }; org.junit.Assert.fail() } catch (e: IllegalStateException) { assertEquals("stopped", e.message) }
    }
}
