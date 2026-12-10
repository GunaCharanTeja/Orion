package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DetectionTest {

    @get:Rule val temp = TemporaryFolder()

    private fun file(path: String, text: String = "") = File(temp.root, path).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

    private val noProduct: (File) -> String? = { null }

    @Test fun gogFileNamesTheGame() {
        file("Dead Space/goggame-1312818781.info", """{"gameId":"1312818781","rootGameId":"1312818781","name":"Dead Space"}""")
        val found = GameIdentifier.identify(file("Dead Space/Dead Space.exe"), noProduct)
        assertEquals("1312818781", found.gogId)
        assertEquals(GameIdentifier.Clue.GOG_FILE, found.clue)
    }

    @Test fun steamIdFileAboveTheProgramCounts() {
        file("Hollow Knight/steam_appid.txt", "367520\n")
        assertEquals(367520, GameIdentifier.identify(file("Hollow Knight/bin/hollow_knight.exe"), noProduct).steamId)
    }

    @Test fun sampleAppIdIsIgnored() {
        file("Game/steam_appid.txt", "480")
        assertEquals(null, GameIdentifier.identify(file("Game/thing.exe"), noProduct).steamId)
    }

    @Test fun productNameBeatsTheFileName() {
        val found = GameIdentifier.identify(file("x/DS.exe"), { "Dead Space ™" })
        assertEquals("Dead Space", found.name)
        assertEquals(GameIdentifier.Clue.PROGRAM, found.clue)
    }

    @Test fun folderNamesAGenericProgram() {
        assertEquals("Max Payne 3", GameIdentifier.identify(file("Max.Payne.3-RELOADED/game.exe"), noProduct).name)
        assertEquals("Hollow Knight", GameIdentifier.identify(file("Games/x/HollowKnight.exe"), noProduct).name)
    }

    @Test fun scoresNames() {
        assertEquals(3, ArtFinder.score("Dead Space", "Dead Space (2008)"))
        assertEquals(3, ArtFinder.score("Grand Theft Auto 4", "Grand Theft Auto IV"))
        assertEquals(2, ArtFinder.score("Batman Arkham City", "Batman: Arkham City - Game of the Year Edition"))
        assertEquals(0, ArtFinder.score("Dead Space", "Dead Space 3"))
        assertEquals(1, ArtFinder.score("Grand Theft Auto V", "Grand Theft Auto V Legacy"))
        assertEquals(0, ArtFinder.score("Dead Space", "Hollow Knight"))
    }

    @Test fun anOlderProgramDoesNotGetTheRemake() {
        val finder = ArtFinder("") { url, _ ->
            when {
                "storesearch" in url -> """{"items":[{"id":1693980,"name":"Dead Space"},{"id":1238060,"name":"Dead Space 3"},{"id":17470,"name":"Dead Space (2008)"}]}"""
                "appids=1693980" in url -> """{"1693980":{"data":{"release_date":{"date":"27 Jan, 2023"}}}}"""
                "appids=17470" in url -> """{"17470":{"data":{"release_date":{"date":"9 Jan, 2009"}}}}"""
                else -> null
            }
        }
        val identity = GameIdentifier.Identity("Dead Space", clue = GameIdentifier.Clue.PROGRAM)
        assertEquals("17470", finder.find(identity, 2008)!!.id)
        assertEquals("1693980", finder.find(identity, 2023)!!.id)
        assertEquals("1693980", finder.find(identity, null)!!.id)
    }

    @Test fun searchTermsLoseEditionAndDash() {
        assertEquals("Batman Arkham City", ArtFinder.query("Batman - Arkham City GOTY"))
        assertEquals("Just Cause 2", ArtFinder.query("Just Cause 2 - Complete Edition"))
        assertEquals("Dead Space", ArtFinder.query("Dead Space (2008)"))
        assertEquals("Gold Rush", ArtFinder.query("Gold Rush"))
    }

    @Test fun graphicsApiFromLibraries() {
        assertEquals("Direct3D 9", PeHeader.graphicsApi(setOf("d3d9.dll", "opengl32.dll")))
        assertEquals("Direct3D 9\u201311", PeHeader.graphicsApi(setOf("d3d9.dll", "d3d11.dll")))
        assertEquals("OpenGL", PeHeader.graphicsApi(setOf("opengl32.dll")))
        assertEquals("Direct3D 9", PeHeader.graphicsApi(setOf("d3d9.dll"), setOf("d3d9.dll", "d3d10.dll")))
        assertEquals("Direct3D 11–12", PeHeader.graphicsApi(setOf("d3d11.dll", "d3d12.dll"), setOf("d3d9.dll")))
        assertEquals(null, PeHeader.graphicsApi(setOf("kernel32.dll")))
    }

    @Test fun theFolderNameIsTriedWhenTheProgramNameFindsNothing() {
        val finder = ArtFinder("") { url, _ -> if ("term=Max+Payne+3" in url) """{"items":[{"id":204100,"name":"Max Payne 3"}]}""" else """{"items":[]}""" }
        val identity = GameIdentifier.identify(file("Max Payne 3/MP3.exe"), { "Rage Tool" })
        assertEquals("204100", finder.find(identity, null)!!.id)
    }

    /**
     * The real network and every installed game under ORION_GAMES; covers are saved in ORION_OUT to be looked at.
     * "bare" is what the same program would get with no store files around it.
     */
    @Test fun liveGames() {
        val roots = (System.getenv("ORION_GAMES") ?: "").split(';').map(::File).filter { it.isDirectory }
        val out = File(System.getenv("ORION_OUT") ?: "")
        assumeTrue(roots.isNotEmpty() && out.path.isNotEmpty())
        val skip = Regex("(?i)unins.*|.*redist.*|dxsetup|dotnetfx.*|amd_.*|physx.*|unitycrashhandler.*|ue3shader.*|language_setup")
        val finder = ArtFinder(System.getenv("ORION_SGDB_KEY") ?: "")
        fun show(m: ArtFinder.Match?) = m?.let { "${it.source} ${it.id} '${it.title}' ${it.year ?: ""}" } ?: "NOTHING"
        for (games in roots) for (game in games.listFiles()!!.filter { it.isDirectory }.sorted()) {
            val programs = game.walk().maxDepth(5)
                .filter { it.isFile && it.extension.equals("exe", true) && !skip.matches(it.nameWithoutExtension) }
                .sortedByDescending { it.length() }.toList()
            for (program in programs) {
                val label = program.relativeTo(games).path
                val header = PeHeader.read(program)
                val identity = GameIdentifier.identify(program)
                val match = finder.find(identity, header?.builtYear)
                val product = com.orion.emu.win32.PEParser.getFileVersionInfo(program)?.ProductName
                val bare = GameIdentifier.identify(program, storeFiles = false)
                val byName = finder.find(bare, header?.builtYear)
                println("GAME $label")
                println("GAME    header=$header")
                println("GAME    name='${identity.name}' gog=${identity.gogId} steam=${identity.steamId} product='$product' folder/file='${GameIdentifier.nameFromPath(program)}'")
                println("GAME    match=${show(match)}")
                println("GAME    bare('${bare.name}')=${show(byName)}")
                val stem = label.replace(Regex("[^A-Za-z0-9]+"), "_")
                match?.let { println("GAME    cover=${ArtFinder.download(it.covers, File(out, "$stem.store.jpg"))}") }
                match?.let {
                    val wide = ArtFinder.download(it.wides, File(out, "$stem.wide.jpg"))
                    val hero = ArtFinder.download(it.heroes, File(out, "$stem.hero.jpg"))
                    val logo = ArtFinder.download(it.logos, File(out, "$stem.logo.png"))
                    println("GAME    wide=$wide hero=$hero logo=$logo trailer=${it.trailer != null && ArtFinder.httpText(it.trailer, null)?.startsWith("#EXTM3U") == true}")
                }
                byName?.let { println("GAME    barecover=${ArtFinder.download(it.covers, File(out, "$stem.bare.jpg"))}") }
            }
        }
    }

    /** The real network and a real installed game; runs only with ORION_LIVE set to the game's program. */
    @Test fun live() {
        val path = System.getenv("ORION_LIVE") ?: ""
        assumeTrue(File(path).isFile)
        val program = File(path)
        val header = PeHeader.read(program)!!
        val identity = GameIdentifier.identify(program)
        val finder = ArtFinder(System.getenv("ORION_SGDB_KEY") ?: "")
        val match = finder.find(identity, header.builtYear)
        println("LIVE header=$header")
        println("LIVE identity=$identity")
        println("LIVE match=${match?.source} ${match?.id} '${match?.title}' ${match?.year}")
        val cover = File(temp.root, "cover.jpg")
        println("LIVE cover=${match != null && ArtFinder.download(match.covers, cover)} ${cover.length()} bytes")
        val byName = finder.find(identity.copy(gogId = null, steamId = null), header.builtYear)
        println("LIVE by name alone=${byName?.source} ${byName?.id} '${byName?.title}' ${byName?.year}")
    }
}
