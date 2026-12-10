package com.orion.emu

import com.orion.emu.steam.AntiCheat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiCheatTest {
    private fun find(vararg paths: String) = AntiCheat.find(paths.asSequence())

    @Test
    fun seesEasyAntiCheatByFolderOrLauncher() {
        assertEquals(listOf(AntiCheat.Kind.EASY), find("Game/EasyAntiCheat/settings.json"))
        assertEquals(listOf(AntiCheat.Kind.EASY), find("start_protected_game.exe"))
        assertEquals(listOf(AntiCheat.Kind.EASY), find("Engine\\Binaries\\EasyAntiCheat_EOS_Setup.exe"))
    }

    @Test
    fun seesBattlEyeAndSeveralAtOnce() {
        assertEquals(listOf(AntiCheat.Kind.BATTLEYE), find("BattlEye/BEService_x64.exe"))
        assertEquals(listOf(AntiCheat.Kind.EASY, AntiCheat.Kind.BATTLEYE), find("BattlEye/BEClient_x64.dll", "EasyAntiCheat/a.dll"))
    }

    @Test
    fun anOrdinaryGameShowsNone() {
        assertTrue(find("game.exe", "data/pak0.pak", "Engine/Binaries/Win64/anti_aliasing.dll").isEmpty())
        assertNull(AntiCheat.warning(emptyList()))
    }

    @Test
    fun theWarningNamesWhatWasFound() {
        val text = AntiCheat.warning(listOf(AntiCheat.Kind.EASY, AntiCheat.Kind.BATTLEYE))!!
        assertTrue(text.startsWith("Easy Anti-Cheat and BattlEye"))
    }
}
