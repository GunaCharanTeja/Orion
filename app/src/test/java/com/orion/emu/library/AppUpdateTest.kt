package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    private fun release(code: Int = 5, minSdk: Int = 28, needsBase: Int = 0, rollout: Int = 100, withdrawn: Boolean = false) =
        Release(code, "1.$code", minSdk, Asset(listOf("https://example.org/orion.apk"), 10, "ab"), "", needsBase, rollout, withdrawn)

    @Test
    fun aNewerReleaseIsOffered() {
        val newer = release(code = 5)
        assertSame(newer, AppUpdate.pick(newer, current = 4, sdk = 34, bucket = 10, baseLevel = 22))
    }

    @Test
    fun theSameOrAnOlderReleaseIsNot() {
        assertNull(AppUpdate.pick(release(code = 4), current = 4, sdk = 34, bucket = 0, baseLevel = 22))
        assertNull(AppUpdate.pick(release(code = 3), current = 4, sdk = 34, bucket = 0, baseLevel = 22))
        assertNull(AppUpdate.pick(null, current = 4, sdk = 34, bucket = 0, baseLevel = 22))
    }

    @Test
    fun aWithdrawnReleaseIsNot() {
        assertNull(AppUpdate.pick(release(withdrawn = true), current = 4, sdk = 34, bucket = 0, baseLevel = 22))
    }

    @Test
    fun aReleaseForANewerAndroidIsNot() {
        assertNull(AppUpdate.pick(release(minSdk = 31), current = 4, sdk = 30, bucket = 0, baseLevel = 22))
        assertTrue(AppUpdate.pick(release(minSdk = 31), current = 4, sdk = 31, bucket = 0, baseLevel = 22) != null)
    }

    @Test
    fun aReleaseGoesOnlyToTheShareItWasRolledOutTo() {
        val tenPercent = release(rollout = 10)
        assertTrue(AppUpdate.pick(tenPercent, current = 4, sdk = 34, bucket = 9, baseLevel = 22) != null)
        assertNull(AppUpdate.pick(tenPercent, current = 4, sdk = 34, bucket = 10, baseLevel = 22))
        assertNull(AppUpdate.pick(release(rollout = 0), current = 4, sdk = 34, bucket = 0, baseLevel = 22))
    }

    @Test
    fun aReleaseThatNeedsANewerSystemWaitsForIt() {
        assertNull(AppUpdate.pick(release(needsBase = 23), current = 4, sdk = 34, bucket = 0, baseLevel = 22))
        assertTrue(AppUpdate.pick(release(needsBase = 22), current = 4, sdk = 34, bucket = 0, baseLevel = 22) != null)
    }

    @Test
    fun aCheckIsNotRepeatedWithinTwelveHoursUnlessAsked() {
        val hour = 60L * 60 * 1000
        assertTrue(AppUpdate.due(lastCheck = 0, now = 1000, forced = false))
        assertFalse(AppUpdate.due(lastCheck = 1000, now = 1000 + 11 * hour, forced = false))
        assertTrue(AppUpdate.due(lastCheck = 1000, now = 1000 + 12 * hour, forced = false))
        assertTrue(AppUpdate.due(lastCheck = 1000, now = 1000 + hour, forced = true))
    }

    @Test
    fun aClockSetBackDoesNotBlockChecking() {
        assertTrue(AppUpdate.due(lastCheck = 5_000_000, now = 1_000, forced = false))
        assertEquals(12L * 60 * 60 * 1000, AppUpdate.CHECK_EVERY_MS)
    }
}

class ChangelogTest {
    private val text = "## 1.0.1\n- Faster start\n- Fixes\n\n## 1.0.0\n- The first Orion.\n"

    @org.junit.Test fun `a version's part is found`() =
        org.junit.Assert.assertEquals("- Faster start\n- Fixes", AppUpdate.section(text, "1.0.1"))

    @org.junit.Test fun `the last part is found`() =
        org.junit.Assert.assertEquals("- The first Orion.", AppUpdate.section(text, "1.0.0"))

    @org.junit.Test fun `a missing version gives nothing`() = org.junit.Assert.assertNull(AppUpdate.section(text, "2.0"))
}
