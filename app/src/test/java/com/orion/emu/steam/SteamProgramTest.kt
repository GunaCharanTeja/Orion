package com.orion.emu.steam

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SteamProgramTest {

    private fun folder(vararg files: Pair<String, Int>): File {
        val root = Files.createTempDirectory("steamgame").toFile()
        root.deleteOnExit()
        for ((path, size) in files) File(root, path).apply { parentFile.mkdirs(); writeBytes(ByteArray(size)) }
        return root
    }

    @Test
    fun theLargestProgramThatIsNoHelperIsTheGame() {
        val root = folder("Game/Bin/TS4_x64.exe" to 5000, "Game/Bin/TS4_Launcher.exe" to 900, "unins000.exe" to 9000, "vc_redist.x64.exe" to 9000, "ReadMe.txt" to 99999)
        assertEquals("Game/Bin/TS4_x64.exe", SteamData.guessProgram(root))
    }

    @Test
    fun aFolderWithNoProgramGivesNothing() {
        assertNull(SteamData.guessProgram(folder("data.pak" to 10, "Support/setup.exe" to 10)))
    }

    @Test
    fun programsDeeperThanThreeFoldersAreNotLookedFor() {
        assertNull(SteamData.guessProgram(folder("a/b/c/d/game.exe" to 10)))
    }

    private fun launch(executable: String, dlc: String = "") = SteamLaunch(0, executable, "", "", "", "windows", "", "", dlc, "")

    @Test
    fun aGameWhoseEntriesAllAskForDlcStillHasAProgram() {
        val app = SteamApp(1, "Game", "game", "windows", "Game", 1, emptyList(), listOf(launch("Game/Bin/TS4_x64.exe", dlc = "1234")), setOf("english"))
        assertEquals("Game/Bin/TS4_x64.exe", app.defaultLaunch()?.executable)
    }

    @Test
    fun anEntryWithoutDlcIsStillPreferred() {
        val app = SteamApp(1, "Game", "game", "windows", "Game", 1, emptyList(), listOf(launch("dlc.exe", dlc = "1"), launch("main.exe")), setOf("english"))
        assertEquals("main.exe", app.defaultLaunch()?.executable)
    }
}
