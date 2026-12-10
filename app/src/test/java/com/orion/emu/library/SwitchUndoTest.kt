package com.orion.emu.library

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchUndoTest {
    private class Fake(val root: File, var wine: String, var fex: String? = null) {
        fun target() = SwitchUndo.Target(1, "Main", root, wine, fex, null)
    }

    private fun container(wine: String, fex: String? = null): Fake {
        val root = Files.createTempDirectory("orion-undo").toFile()
        File(root, ".wine").mkdirs()
        File(root, ".wine/system.reg").writeText("old system")
        File(root, ".wine/user.reg").writeText("old user")
        return Fake(root, wine, fex)
    }

    @Test
    fun aWineSwitchCanBeUndoneWhileTheContainerIsOnTheNewBuild() {
        val c = container("Proton-1-1")
        SwitchUndo.save(c.root, SwitchUndo.WINE, "Proton-1-1", "Proton-1-2")
        c.wine = "Proton-1-2"
        File(c.root, ".wine/system.reg").writeText("new system")
        val found = SwitchUndo.list(listOf(c.target()))
        assertEquals(1, found.size)
        assertEquals("Proton-1-1", found[0].from)
        SwitchUndo.restoreRegistry(c.root)
        assertEquals("old system", File(c.root, ".wine/system.reg").readText())
        assertEquals("old user", File(c.root, ".wine/user.reg").readText())
    }

    @Test
    fun anUndoIsForgottenOnceTheContainerMovedOnByItself() {
        val c = container("Proton-1-1")
        SwitchUndo.save(c.root, SwitchUndo.WINE, "Proton-1-1", "Proton-1-2")
        c.wine = "Proton-1-3"
        assertTrue(SwitchUndo.list(listOf(c.target())).isEmpty())
        assertFalse(File(c.root, ".orion-backup/undo-wine").exists())
    }

    @Test
    fun aTranslatorSwitchKeepsNoRegistryAndIsDroppedWithItsBuild() {
        val c = container("Proton-1-1", fex = "FEX-2")
        SwitchUndo.save(c.root, SwitchUndo.FEXCORE, "FEX-1", "FEX-2")
        assertFalse(File(c.root, ".orion-backup/undo-fexcore/system.reg").exists())
        assertEquals(1, SwitchUndo.list(listOf(c.target())).size)
        SwitchUndo.dropAllTo(listOf(c.target()), SwitchUndo.FEXCORE, "fex-1")
        assertTrue(SwitchUndo.list(listOf(c.target())).isEmpty())
    }

    @Test
    fun aSecondSwitchReplacesTheFirstNote() {
        val c = container("Proton-1-2")
        SwitchUndo.save(c.root, SwitchUndo.WINE, "Proton-1-1", "Proton-1-2")
        c.wine = "Proton-1-3"
        SwitchUndo.save(c.root, SwitchUndo.WINE, "Proton-1-2", "Proton-1-3")
        val found = SwitchUndo.list(listOf(c.target()))
        assertEquals(1, found.size)
        assertEquals("Proton-1-2", found[0].from)
    }
}
