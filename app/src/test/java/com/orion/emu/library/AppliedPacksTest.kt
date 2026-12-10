package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppliedPacksTest {
    @Test fun `a pack never unpacked is due`() = assertTrue(AppliedPacks.needs(1, null))
    @Test fun `a pack unpacked at its version is not due`() = assertFalse(AppliedPacks.needs(2, 2))
    @Test fun `a newer version is due`() = assertTrue(AppliedPacks.needs(3, 2))
    @Test fun `an older one held is not unpacked over a newer one`() = assertFalse(AppliedPacks.needs(1, 2))

    @Test fun `the BCn layer is unpacked after the libraries it shares a folder with`() {
        val order = AppliedPacks.AT_START
        assertTrue(order.indexOf("graphics_driver/bcn_layer.tzst") > order.indexOf("graphics_driver/extra_libs.tzst"))
    }

    @Test fun `stale packs are those held at an older version`() {
        val folder = kotlin.io.path.createTempDirectory().toFile()
        java.io.File(folder, "a.tzst").writeText("x")
        java.io.File(folder, "b.tzst").writeText("x")
        val index = PackIndex(java.io.File(folder, "index.json")).apply { put("a.tzst", 1); put("b.tzst", 2) }
        fun pack(id: String, v: Int) = Pack(id, v, Asset(listOf("https://x/$id"), 1, "0".repeat(64), 0), false, 0)
        val stale = Base.stale(listOf(pack("a.tzst", 2), pack("b.tzst", 2), pack("c.tzst", 1)), index, folder) { false }
        assertEquals(listOf("a.tzst"), stale.map { it.id })
        // an older pack is no reason to stop the player; a missing one is
        val missing = Base.missing(listOf(pack("a.tzst", 2), pack("c.tzst", 1)), index, folder, olderIsFine = true) { false }
        assertEquals(listOf("c.tzst"), missing.map { it.id })
        folder.deleteRecursively()
    }
}
