package com.orion.emu.steam

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamAdoptTest {

    private fun depot(id: Int, manifest: Long, fromApp: Int? = null, dlc: Int? = null) =
        SteamDepot(id, "windows", "", "", false, dlc, false, fromApp, manifest, 10, 100)

    private fun game(id: Int, dir: String, vararg depots: SteamDepot) =
        SteamApp(id, "Game $id", "game", "windows", dir, 500, depots.toList(), emptyList(), setOf("english"))

    private fun folder(name: String) = File("/phone/OrionGames/Steam/$name")

    @Test
    fun aFolderWithTheGamesNameAndDepotIsFound() {
        val found = SteamAdopt.match(listOf(game(440, "Team Fortress 2", depot(441, 7), depot(232250, 9))), folder("Team Fortress 2"), mapOf(441 to 7L, 232250 to 9L))
        assertNotNull(found)
        assertEquals(440, found!!.game.id)
        assertEquals(setOf(441, 232250), found.depots.map { it.id }.toSet())
        assertTrue(found.upToDate)
    }

    @Test
    fun aDepotAtAnOlderManifestIsNotUpToDate() {
        val found = SteamAdopt.match(listOf(game(440, "Team Fortress 2", depot(441, 8))), folder("Team Fortress 2"), mapOf(441 to 7L))
        assertFalse(found!!.upToDate)
        assertEquals(7L, found.depots.single().manifest)
    }

    @Test
    fun noNoteMeansNoMatch() {
        assertNull(SteamAdopt.match(listOf(game(440, "Team Fortress 2", depot(441, 7))), folder("Team Fortress 2"), emptyMap()))
    }

    @Test
    fun theFolderNameMustBeTheSameToTheLetter() {
        assertNull(SteamAdopt.match(listOf(game(440, "Team Fortress 2", depot(441, 7))), folder("team fortress 2"), mapOf(441 to 7L)))
    }

    @Test
    fun aGameWhoseDepotsAreNotInTheNoteIsNotTaken() {
        assertNull(SteamAdopt.match(listOf(game(440, "Team Fortress 2", depot(441, 7))), folder("Team Fortress 2"), mapOf(999 to 1L)))
    }

    @Test
    fun theRightGameIsPickedWhenTwoShareAFolderName() {
        val other = game(1, "Shared", depot(10, 1))
        val mine = game(2, "Shared", depot(20, 2))
        assertEquals(2, SteamAdopt.match(listOf(other, mine), folder("Shared"), mapOf(20 to 2L))!!.game.id)
    }

    @Test
    fun dlcDepotsKeepTheirDlc() {
        val found = SteamAdopt.match(listOf(game(5, "G", depot(51, 1), depot(52, 2, dlc = 77))), folder("G"), mapOf(51 to 1L, 52 to 2L))!!
        assertEquals(77, found.depots.first { it.id == 52 }.dlc)
    }

    @Test
    fun theNoteIsReadLineByLineAndJunkIsSkipped() {
        val file = File.createTempFile("note", ".txt")
        file.writeText("441 7\nnot a line\n232250 9\n\n12\n")
        assertEquals(mapOf(441 to 7L, 232250 to 9L), SteamAdopt.readNote(file))
        file.delete()
        assertTrue(SteamAdopt.readNote(File("/nope/missing")).isEmpty())
    }
}
