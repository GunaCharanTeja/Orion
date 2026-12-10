package com.orion.emu.library

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FolderCopyTest {

    @get:Rule val temp = TemporaryFolder()

    private fun file(root: File, path: String, bytes: ByteArray = path.toByteArray()) =
        File(root, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }

    @Test fun aFolderArrivesWholeAndTheOriginalStays() {
        val from = temp.newFolder("from")
        val big = ByteArray(3_000_000) { (it * 31).toByte() }
        file(from, "Binaries/Win32/Game.exe")
        file(from, "Data/big.pak", big)
        File(from, "Empty").mkdirs()
        val to = File(temp.root, "to")
        var heard = 0L
        FolderCopy.copy(from, to, { heard += it })
        assertArrayEquals(big, File(to, "Data/big.pak").readBytes())
        assertEquals("Binaries/Win32/Game.exe", File(to, "Binaries/Win32/Game.exe").readText())
        assertEquals(true, File(to, "Empty").isDirectory)
        assertEquals(big.size + "Binaries/Win32/Game.exe".length.toLong(), heard)
        assertEquals(true, File(from, "Data/big.pak").isFile)
    }

    @Test fun nothingIsWrittenOverAndAStopIsHeeded() {
        val from = temp.newFolder("from")
        file(from, "a.bin", ByteArray(5_000_000))
        assertThrows(java.io.IOException::class.java) { FolderCopy.copy(from, temp.newFolder("taken")) }
        var asked = 0
        assertThrows(IllegalStateException::class.java) {
            FolderCopy.copy(from, File(temp.root, "stopped"), check = { check(++asked < 4) })
        }
    }

    @Test fun anEngineBesideTheGameBelongsToIt() {
        val root = temp.newFolder("Packaged")
        File(root, "Engine/Binaries").mkdirs()
        assertEquals(root, FolderCopy.wholeFolder(file(root, "Project/Binaries/Win64/p.exe")))
        val plain = temp.newFolder("Plain")
        assertEquals(plain, FolderCopy.wholeFolder(file(plain, "bin/x64/p.exe")))
    }

    @Test fun theProgramIsFoundWhateverItsLetters() {
        val root = temp.newFolder("g")
        file(root, "Binaries/Win32/Game.exe")
        assertEquals("Game.exe", FolderCopy.spelt(root, "binaries/win32/game.EXE").name)
    }

    @Test fun aShortcutIsPointedElsewhereAndKeepsItsArguments() {
        val before = "Exec=env WINEPREFIX=\"/p\" wine " + DosPaths.execValue("F:\\Games\\My Game\\My Game.exe") + " -dx11"
        assertEquals(
            "Exec=env WINEPREFIX=\"/p\" wine " + DosPaths.execValue("C:\\Games\\My Game\\My Game.exe") + " -dx11",
            DosPaths.retargeted(before, "My Game.exe", "C:\\Games\\My Game\\My Game.exe"),
        )
        assertNull(DosPaths.retargeted(before, "other.exe", "C:\\a.exe"))
        assertNull(DosPaths.retargeted("Name=My Game.exe", "My Game.exe", "C:\\a.exe"))
    }

    @Test fun driveCIsAddedToTheContainersDrives() {
        val drives = DosPaths.withC(DosPaths.parse("F:/storage/emulated/0"), "/data/home/x/.wine/drive_c")
        assertEquals("/data/home/x/.wine/drive_c/Games/a.exe", DosPaths.toAndroid("C:\\Games\\a.exe", drives))
        assertFalse(DosPaths.toDos("/storage/emulated/0/a.exe", drives)!!.startsWith("C:"))
    }
}
