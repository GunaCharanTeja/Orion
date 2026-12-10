package com.orion.emu

import com.orion.emu.steam.SteamDownloads
import org.junit.Assert.assertEquals
import org.junit.Test

class SteamDownloadsTest {

    @Test
    fun timeLeftIsSaidInTheLargestUnitThatFits() {
        assertEquals("under a minute left", SteamDownloads.timeLeft(20))
        assertEquals("about 1 min left", SteamDownloads.timeLeft(60))
        assertEquals("about 28 min left", SteamDownloads.timeLeft(28 * 60 + 10))
        assertEquals("about 1 h 5 min left", SteamDownloads.timeLeft(3900))
        assertEquals("about 2 h 0 min left", SteamDownloads.timeLeft(2 * 3600 + 10))
        assertEquals("<1 min", SteamDownloads.timeLeft(20, short = true))
        assertEquals("28 min", SteamDownloads.timeLeft(28 * 60 + 10, short = true))
        assertEquals("1 h 5 min", SteamDownloads.timeLeft(3900, short = true))
    }
}
