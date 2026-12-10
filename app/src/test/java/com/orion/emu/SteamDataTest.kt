package com.orion.emu

import com.orion.emu.steam.DockReport
import com.orion.emu.steam.InstalledDepot
import com.orion.emu.steam.SteamData
import `in`.dragonbra.javasteam.types.KeyValue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

class SteamDataTest {

    private val info = """
        "appinfo"
        {
            "appid" "100"
            "common"
            {
                "name" "A \"Quoted\" Game"
                "type" "Game"
                "oslist" "windows,macos"
                "supported_languages" { "english" { "supported" "true" } "german" { "supported" "true" } }
            }
            "config"
            {
                "installdir" "A Game"
                "launch"
                {
                    "1" { "executable" "bin\\x64\\game.exe" "type" "default" "config" { "oslist" "windows" "osarch" "64" } }
                    "0" { "executable" "Game.app" "config" { "oslist" "macos" } }
                    "2" { "executable" "..\\evil.exe" }
                    "3" { "executable" "tools\\server.exe" "type" "server" }
                    "4" { "executable" "old.exe" "config" { "osarch" "32" } }
                }
            }
            "depots"
            {
                "101" { "manifests" { "public" { "gid" "9000000000000000001" "size" "1000" "download" "400" } } }
                "102" { "config" { "oslist" "macos" } "manifests" { "public" { "gid" "2" } } }
                "103" { "config" { "oslist" "windows" "osarch" "64" } "manifests" { "public" { "gid" "3" "size" "5000" } } }
                "104" { "config" { "oslist" "windows" "osarch" "32" } "manifests" { "public" { "gid" "4" } } }
                "105" { "config" { "language" "german" } "manifests" { "public" { "gid" "5" } } }
                "106" { "config" { "language" "english" } "manifests" { "public" "6" } }
                "107" { "dlcappid" "555" "manifests" { "public" { "gid" "7" } } }
                "228989" { "sharedinstall" "1" "depotfromapp" "228980" }
                "201" { "depotfromapp" "200" }
                "branches" { "public" { "buildid" "4242" } }
            }
        }
    """.trimIndent()

    private fun app() = SteamData.app(SteamData.keyValues(info.toByteArray()))!!

    @Test
    fun readsAnApp() {
        val app = app()
        assertEquals(100, app.id)
        assertEquals("A \"Quoted\" Game", app.name)
        assertEquals("A Game", app.installFolder())
        assertEquals(4242L, app.buildId)
        assertTrue(app.installable)
    }

    @Test
    fun survivesTheLibrarysOwnTextForm() {
        val root = KeyValue()
        assertTrue(root.readAsText(info.byteInputStream()))
        val out = ByteArrayOutputStream()
        root.saveToStream(out, false)
        assertEquals(app(), SteamData.app(SteamData.keyValues(out.toByteArray())))
    }

    @Test
    fun takesTheWindowsDepots() {
        assertEquals(listOf(101, 103, 106, 201), app().depots("english").map { it.id })
        assertEquals(listOf(101, 103, 105, 201), app().depots("german").map { it.id })
        // an unknown language falls back to English
        assertEquals(listOf(101, 103, 106, 201), app().depots("polish").map { it.id })
        assertEquals(9000000000000000001L, app().depots().first().manifest)
        assertEquals(6L, app().depots().first { it.id == 106 }.manifest)
    }

    @Test
    fun takesAnOwnersManifest() {
        val owner = SteamData.app(
            SteamData.keyValues(
                """"appinfo" { "appid" "200" "common" { "name" "Owner" } "depots" { "201" { "manifests" { "public" { "gid" "77" "size" "10" } } } } }""".toByteArray(),
            ),
        )!!
        val depot = SteamData.inherit(app(), mapOf(200 to owner)).depots.first { it.id == 201 }
        assertEquals(77L, depot.manifest)
        assertEquals(200, depot.fromApp)
    }

    @Test
    fun offersOnlySafeWindowsLaunches() {
        assertEquals(listOf(1), app().windowsLaunches().map { it.index })
        assertEquals("bin\\x64\\game.exe", app().defaultLaunch()!!.executable)
    }

    @Test
    fun refusesFoldersThatLeave() {
        for (bad in listOf("", ".", "..", "a/b", "a\\b", "C:", "x.")) assertNull(bad, SteamData.folderName(bad))
        assertNull(SteamData.relativeFile("a\\..\\..\\b.exe"))
        assertNull(SteamData.relativeFile("c:\\windows\\x.exe"))
        assertEquals("a/b.exe", SteamData.relativeFile(".\\a\\b.exe"))
    }

    @Test
    fun writesAndReadsAnInstallRecord() {
        val depots = listOf(InstalledDepot(103, 3, 5000), InstalledDepot(101, -5, 1000))
        val text = SteamData.manifest(100, "A \"Quoted\" Game", "A Game", 4242, 76561198000000000L, depots, listOf(201 to 200), listOf("bin/game.exe"), now = 1)
        val record = SteamData.record(text.toByteArray())!!
        assertEquals(100, record.appId)
        assertEquals("A Game", record.installDir)
        assertEquals(4242L, record.buildId)
        assertTrue(record.finished)
        assertTrue(record.customFiles)
        assertEquals(depots.sortedBy { it.id }, record.depots)
        assertTrue(text.contains("\"SizeOnDisk\"\t\t\"6000\""))
        assertTrue(text.contains("bin\\\\game.exe"))
    }

    private fun token(subject: Long, expiry: Long): String {
        val url = Base64.getUrlEncoder().withoutPadding()
        return listOf("""{"typ":"JWT"}""", """{"sub":"$subject","exp":$expiry}""", "signature").joinToString(".") { url.encodeToString(it.toByteArray()) }
    }

    @Test
    fun readsATokensAccount() {
        val made = token(76561198000000123L, 2000)
        assertEquals(76561198000000123L, SteamData.tokenSubject(made))
        assertEquals(2000L, SteamData.tokenExpiry(made))
        assertNull(SteamData.tokenSubject("not a token"))
    }

    @Test
    fun handsOverTheSignInAsTheDockReadsIt() {
        val made = token(76561198000000123L, 2000)
        val bytes = SteamData.handoff("someone", made, 100)
        assertArrayEquals("MDOCK001".toByteArray(), bytes.copyOfRange(0, 8))
        assertEquals(24 + 7 + made.length, bytes.size)
        assertEquals(100, bytes[16].toInt())
        // for the check against the dock's own parser (steamdock/check-handoff.sh)
        File("build/steam-handoff.bin").apply { parentFile?.mkdirs() }.writeBytes(bytes)
        assertNotNull(runCatching { SteamData.handoff("with space", made, 100) }.exceptionOrNull())
        assertNotNull(runCatching { SteamData.handoff("someone", token(5, 2000), 100) }.exceptionOrNull())
    }

    @Test
    fun readsTheDocksReport() {
        val running = DockReport.parse("[steam-host] ml1830 probe-start-bits=64\n[steam-host] ml1820 client-sha256=abc\n[steam-host] ml1830 launch-game-running=1\n")
        assertNull(running.result)
        assertNull(running.failure())
        assertTrue(running.gameRunning)
        val refused = DockReport.parse("[steam-host] ml1830 session-connection-result=15\r\n[steam-host] ml1830 probe-result=34\r\n")
        assertEquals(34, refused.result)
        assertTrue(refused.failure()!!.contains("no longer accepts"))
        assertNull(DockReport.parse("[steam-host] ml1830 probe-result=0").failure())
        // only a game that ran and ended closes the session
        assertTrue(DockReport.parse("[steam-host] ml1830 launch-game-ended=1\n[steam-host] ml1830 probe-result=0").gameOver)
        assertTrue(!DockReport.parse("[steam-host] ml1830 probe-result=0").gameOver)
    }

    private val withBranches = """
        "appinfo"
        {
            "appid" "300"
            "common" { "name" "Branchy" "type" "Game" "oslist" "windows" }
            "config"
            {
                "installdir" "Branchy"
                "launch"
                {
                    "0" { "executable" "game.exe" "config" { "oslist" "windows" } }
                    "1" { "executable" "game_dx11.exe" "config" { "oslist" "windows" "betakey" "dx11_non-rt" } }
                }
            }
            "depots"
            {
                "301" { "manifests" { "public" { "gid" "10" "size" "1000" "download" "400" } "dx11_non-rt" { "gid" "20" "size" "900" "download" "300" } } }
                "302" { "manifests" { "public" { "gid" "11" "size" "50" "download" "20" } } }
                "branches"
                {
                    "public" { "buildid" "100" }
                    "dx11_non-rt" { "buildid" "90" "description" "No ray tracing" "timeupdated" "5" }
                    "secret" { "buildid" "95" "pwdrequired" "1" }
                }
            }
        }
    """.trimIndent()

    @Test
    fun readsTheVersionsOfAnApp() {
        val app = SteamData.app(SteamData.keyValues(withBranches.toByteArray()))!!
        assertEquals(listOf("dx11_non-rt"), app.versions().map { it.name })
        assertEquals("No ray tracing", app.versions().single().description)
        assertTrue(app.offers("public") && app.offers("DX11_non-rt") && !app.offers("secret") && !app.offers("gone"))
        assertEquals(100L, app.buildOn("public"))
        assertEquals(90L, app.buildOn("dx11_non-rt"))
        assertEquals(0L, app.buildOn("gone"))
    }

    @Test
    fun aVersionHasItsOwnManifestsAndLaunches() {
        val app = SteamData.app(SteamData.keyValues(withBranches.toByteArray()))!!
        val beta = app.onBranch("dx11_non-rt")
        assertEquals(90L, beta.buildId)
        assertEquals("dx11_non-rt", beta.branch)
        // the depot the branch lists is at its manifest; the one it leaves out is not fetched
        assertEquals(20L, beta.depots.first { it.id == 301 }.manifest)
        assertEquals(300L, beta.depots.first { it.id == 301 }.downloadBytes)
        assertEquals(0L, beta.depots.first { it.id == 302 }.manifest)
        assertEquals(listOf(0, 1), beta.windowsLaunches().map { it.index })
        // the default keeps what it had, and a launch tied to a beta is not offered there
        assertEquals(10L, app.onBranch("public").depots.first { it.id == 301 }.manifest)
        assertEquals(listOf(0), app.windowsLaunches().map { it.index })
    }

    @Test
    fun theInstallRecordKeepsTheVersion() {
        val depots = listOf(InstalledDepot(301, 20, 900))
        val text = SteamData.manifest(300, "Branchy", "Branchy", 90, 76561198000000000L, depots, branch = "dx11_non-rt")
        assertTrue(text.contains("\"BetaKey\"\t\t\"dx11_non-rt\""))
        assertEquals("dx11_non-rt", SteamData.record(text.toByteArray())!!.branch)
        val plain = SteamData.manifest(300, "Branchy", "Branchy", 100, 76561198000000000L, depots)
        assertTrue(!plain.contains("BetaKey"))
        assertEquals("public", SteamData.record(plain.toByteArray())!!.branch)
    }

    private val withDlc = """
        "appinfo"
        {
            "appid" "400"
            "common" { "name" "Extras" "type" "Game" "oslist" "windows" }
            "config" { "installdir" "Extras" }
            "depots"
            {
                "401" { "config" { "oslist" "windows" } "manifests" { "public" { "gid" "1" "size" "1000" "download" "400" } } }
                "402" { "dlcappid" "4001" "config" { "oslist" "windows" } "manifests" { "public" { "gid" "2" "size" "300" "download" "100" } } }
                "403" { "dlcappid" "4001" "config" { "oslist" "windows" } "manifests" { "public" { "gid" "3" "size" "200" "download" "50" } } }
                "404" { "dlcappid" "4002" "config" { "oslist" "windows" } "manifests" { "public" { "gid" "4" "size" "70" "download" "30" } } }
                "405" { "dlcappid" "4003" "config" { "oslist" "linux" } "manifests" { "public" { "gid" "5" "size" "9" "download" "9" } } }
            }
        }
    """.trimIndent()

    @Test
    fun dlcIsLeftOutUnlessAsked() {
        val app = SteamData.app(SteamData.keyValues(withDlc.toByteArray()))!!
        assertEquals(listOf(401), app.depots().map { it.id })
        assertEquals(listOf(401, 402, 403), app.depots(dlc = setOf(4001)).map { it.id })
        assertEquals(1000L, app.diskBytes())
        assertEquals(1500L, app.diskBytes(dlc = setOf(4001)))
        assertEquals(1570L, app.diskBytes(dlc = setOf(4001, 4002)))
    }

    @Test
    fun dlcIsGroupedByItsApp() {
        val app = SteamData.app(SteamData.keyValues(withDlc.toByteArray()))!!
        // the Linux-only one has nothing for Windows
        assertEquals(listOf(4001, 4002), app.dlcs().map { it.id })
        assertEquals(listOf(402, 403), app.dlcs().first().depots.map { it.id })
        assertEquals(500L, app.dlcs().first().diskBytes)
    }

    @Test
    fun theRecordNamesTheDlcInstalled() {
        val depots = listOf(InstalledDepot(401, 1, 1000), InstalledDepot(402, 2, 300, 4001), InstalledDepot(403, 3, 200, 4001))
        val record = SteamData.record(SteamData.manifest(400, "Extras", "Extras", 7, 76561198000000000L, depots).toByteArray())!!
        assertEquals(setOf(4001), record.dlc)
    }
}
