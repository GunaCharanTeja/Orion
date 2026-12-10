package com.orion.emu.epic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicLaunchTest {
    @Test fun onlyEpicsOwnShapeOfCodeGoesOnACommandLine() {
        assertTrue(EpicLaunch.validCode("0123456789abcdef0123456789ABCDEF"))
        assertFalse(EpicLaunch.validCode("0123456789abcdef0123456789ABCDE"))
        assertFalse(EpicLaunch.validCode("0123456789abcdef0123456789ABCDE; calc"))
        assertEquals("0123456789abcdef0123456789abcdef", EpicLaunch.code("""{"code":"0123456789abcdef0123456789abcdef","other":1}"""))
        assertNull(EpicLaunch.code("""{"code":"x y"}"""))
        assertNull(EpicLaunch.code("nope"))
    }

    @Test fun namesAreMadeSafeForQuotes() {
        assertEquals("Mr Smith", EpicLaunch.safeName("Mr \"Smith\"&"))
        assertEquals("EpicUser", EpicLaunch.safeName("\"\"&&"))
        assertEquals(64, EpicLaunch.safeName("a".repeat(200)).length)
    }

    @Test fun signInArgumentsSkipWhatTheLineHolds() {
        val code = "0123456789abcdef0123456789abcdef"
        val all = EpicLaunch.parts("-epicapp=X", "Sam", "acc12345", "ns1", code)
        assertEquals(
            listOf("-epicusername=\"Sam\"", "-epicuserid=acc12345", "-epicsandboxid=ns1", "-AUTH_LOGIN=unused", "-AUTH_PASSWORD=$code", "-AUTH_TYPE=exchangecode"), all,
        )
        val some = EpicLaunch.parts("-epicuserid=acc12345 -EPICSANDBOXID=ns1", "Sam", "acc12345", "ns1", null)
        assertEquals(listOf("-epicusername=\"Sam\""), some)
        // a bad sandbox or account name is left out
        assertEquals(listOf("-epicusername=\"Sam\""), EpicLaunch.parts("", "Sam", "../x", "n s", null))
    }

    @Test fun nothingIsAddedWhenNothingWasHeld() {
        assertEquals("-a -b", EpicLaunch.extend("none", "-a -b"))
    }
}
