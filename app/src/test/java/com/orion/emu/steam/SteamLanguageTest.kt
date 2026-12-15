package com.orion.emu.steam

import org.junit.Assert.assertEquals
import org.junit.Test

class SteamLanguageTest {

    private fun depot(id: Int, language: String) = SteamDepot(id, "windows", "", language, false, null, false, null, 7, 10, 100)

    private fun game(languages: Set<String>, vararg depots: SteamDepot) =
        SteamApp(1, "Game", "game", "windows", "Game", 500, depots.toList(), emptyList(), languages)

    @Test
    fun aGameWithAllLanguagesInItsCommonFilesStaysInTheLanguageAskedFor() {
        val app = game(setOf("english", "french", "german"), depot(2, ""))
        assertEquals("french", app.gameLanguage("french"))
        // no file of the game is French, so the files are the common ones
        assertEquals("english", app.depotLanguage("french"))
        assertEquals(listOf(2), app.depots("french").map { it.id })
    }

    @Test
    fun aLanguageThatTheGameDoesNotOfferComesInEnglish() {
        assertEquals("english", game(setOf("english", "german"), depot(2, "")).gameLanguage("thai"))
    }

    @Test
    fun aLanguagePackCountsAsOfferedAndIsDownloaded() {
        val app = game(emptySet(), depot(2, ""), depot(3, "german"), depot(4, "english"))
        assertEquals("german", app.gameLanguage("german"))
        assertEquals(listOf(2, 3), app.depots("german").map { it.id })
    }

    @Test
    fun theNameIsAlwaysSteamsLowerCase() {
        assertEquals("french", game(setOf("english", "french"), depot(2, "")).gameLanguage("French"))
    }
}
