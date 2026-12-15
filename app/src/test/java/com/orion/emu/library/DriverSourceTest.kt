package com.orion.emu.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverSourceTest {
    @Test
    fun faux123PanvkTakesTheUniversalPackageOfVersion2AndTheOlderOnes() {
        val source = DriverSource.PANVK_FAUX123
        assertTrue(source.takes("panvk_faux123_universal_v2.0.0.adpkg.zip"))
        assertTrue(source.takes("panvk_faux123_v1.1.9.adpkg.zip"))
        // the first releases were for a single phone, and a release also carries other files
        assertFalse(source.takes("panvk_faux123_pixel7_v0.11.0.adpkg.zip"))
        assertFalse(source.takes("panvk_faux123_universal_v2.0.0.tar.gz"))
    }
}
