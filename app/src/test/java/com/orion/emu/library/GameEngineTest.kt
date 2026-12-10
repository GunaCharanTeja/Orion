package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GameEngineTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun file(path: String): File = File(folder.root, path).apply {
        parentFile!!.mkdirs()
        writeText("")
    }

    @Test
    fun unityByItsPlayerOrItsDataFolder() {
        file("a/UnityPlayer.dll")
        assertEquals(GameEngine.UNITY, GameEngine.of(file("a/game.exe")))
        file("b/Old Game_Data/mainData")
        assertEquals(GameEngine.UNITY, GameEngine.of(file("b/Old Game.exe")))
    }

    @Test
    fun unrealInTheLayoutsOfVersionsThreeAndFour() {
        file("ue3/Engine/readme")
        assertEquals(GameEngine.UNREAL, GameEngine.of(file("ue3/Binaries/Win32/Game.exe")))
        assertEquals(GameEngine.UNREAL, GameEngine.of(file("ue3/Binaries/ShippingPC.exe")))
        file("ue4/Engine/Binaries/x")
        assertEquals(GameEngine.UNREAL, GameEngine.of(file("ue4/Project/Binaries/Win64/Project-Win64-Shipping.exe")))
        assertEquals(GameEngine.UNREAL, GameEngine.of(file("ue4/Project.exe")))
    }

    @Test
    fun sourceByItsGameFolder() {
        file("src/bin/engine.dll")
        file("src/hl2/gameinfo.txt")
        assertEquals(GameEngine.SOURCE, GameEngine.of(file("src/hl2.exe")))
    }

    @Test
    fun otherProgramsAreLeftAlone() {
        assertNull(GameEngine.of(file("plain/game.exe")))
        file("tools/Binaries/readme")
        assertNull(GameEngine.of(file("tools/Binaries/tool.exe")))
    }

    @Test
    fun argumentsThatChooseAWindowWin() {
        assertTrue(GameEngine.UNITY.alreadySized("-screen-fullscreen 0"))
        assertTrue(GameEngine.UNREAL.alreadySized("-log -ResX=800"))
        assertTrue(GameEngine.SOURCE.alreadySized("-novid -w 800"))
        assertFalse(GameEngine.SOURCE.alreadySized("-novid -nowindowshadows"))
    }
}
