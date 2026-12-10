package com.orion.emu.library

import com.orion.emu.core.StringUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LibraryTest {

    @get:Rule val temp = TemporaryFolder()

    private val drives = DosPaths.parse("F:/storage/emulated/0D:/storage/emulated/0/Download")

    @Test fun drivesAreReadAndWrittenAsTheContainerHoldsThem() {
        assertEquals(listOf(DosPaths.Drive('F', "/storage/emulated/0"), DosPaths.Drive('D', "/storage/emulated/0/Download")), drives)
        assertEquals("F:/storage/emulated/0D:/storage/emulated/0/Download", DosPaths.format(drives))
    }

    @Test fun theClosestDriveGivesTheWindowsPath() {
        assertEquals("D:\\Game\\Dead Space\\Dead Space.exe", DosPaths.toDos("/storage/emulated/0/Download/Game/Dead Space/Dead Space.exe", drives))
        assertEquals("F:\\Games\\a.exe", DosPaths.toDos("/storage/emulated/0/Games/a.exe", drives))
        assertNull(DosPaths.toDos("/storage/1234-ABCD/Games/a.exe", drives))
        assertEquals("/storage/emulated/0/Download/Game/a.exe", DosPaths.toAndroid("D:\\Game\\a.exe", drives))
    }

    @Test fun aMemoryCardGetsADriveOfItsOwn() {
        val more = DosPaths.reaching("/storage/1234-ABCD/Games/x/a.exe", drives)
        assertEquals(DosPaths.Drive('E', "/storage/1234-ABCD"), more.last())
        assertEquals("E:\\Games\\x\\a.exe", DosPaths.toDos("/storage/1234-ABCD/Games/x/a.exe", more))
        assertEquals(drives, DosPaths.reaching("/storage/emulated/0/a.exe", drives))
    }

    /** What the engine reads out of a shortcut has to be the path that was put in. */
    @Test fun aShortcutsPathSurvivesTheEngine() {
        for (dos in listOf(
            "D:\\Game\\Dead Space\\Dead Space.exe", "F:\\a.exe", "D:\\Just Cause 2 - Complete Edition\\JustCause2.exe",
            "E:\\My  Games (x86)\\it's here\\run me.bat", "D:\\wine cellar\\game.exe",
        )) {
            val line = DosPaths.desktopFile("n", "/data/prefix", dos).lines().first { it.startsWith("Exec=") }.removePrefix("Exec=")
            assertEquals(dos, StringUtils.unescape(line.substring(line.lastIndexOf("wine ") + 4)))
        }
    }

    /** The engine's own conversion of Windows links used to drop every space. */
    @Test fun theEnginesEscapingKeepsSpaces() {
        val dos = "C:\\Program Files\\A Game\\a game.exe"
        assertEquals(dos, StringUtils.unescape(StringUtils.escapeFileDOSPath(dos)))
    }

    @Test fun namesBecomeUsableFileNames() {
        assertEquals("Batman - Arkham City", DosPaths.fileName("Batman - Arkham City"))
        assertEquals("S.T.A.L.K.E.R", DosPaths.fileName("S.T.A.L.K.E.R."))
        assertEquals("Half-Life 2 Episode", DosPaths.fileName("Half-Life 2: Episode?"))
        assertEquals("Game (3)", DosPaths.unusedName("Game") { it == "Game" || it == "Game (2)" })
    }

    @Test fun theStoresGameFileMarksTheProgramToPick() {
        val root = temp.newFolder("Asylum")
        File(root, "goggame-1.info").writeText(
            """{"playTasks":[{"isPrimary":true,"category":"launcher","path":"Binaries/BmLauncher.exe"},{"category":"game","path":"Binaries\\Game.exe"}]}""",
        )
        val binaries = File(root, "Binaries").apply { mkdirs() }
        File(binaries, "BmLauncher.exe").writeText("12345678")
        File(binaries, "Game.exe").writeText("1")
        File(binaries, "unins000.exe").writeText("123456789012")
        File(binaries, "readme.txt").writeText("x")
        File(binaries, "data").mkdirs()
        val list = ProgramList.of(binaries)
        assertEquals(listOf("Game.exe", "BmLauncher.exe", "data", "unins000.exe"), list.map { it.file.name })
        assertTrue(list[0].recommended)
        assertTrue(list[3].helper)
        assertTrue(ProgramList.of(temp.root).single().game)
    }

    /** Older GOG files name no categories: only the primary entry is the game, not the setup beside it. */
    @Test fun anOlderGameFileMarksOnlyItsPrimaryProgram() {
        val root = temp.newFolder("Space")
        File(root, "goggame-2.info").writeText(
            """{"playTasks":[{"isPrimary":true,"type":"FileTask","path":"Space.exe"},{"name":"Language Setup","type":"FileTask","path":"language_setup.exe"}]}""",
        )
        File(root, "Space.exe").writeText("1")
        File(root, "language_setup.exe").writeText("12")
        val list = ProgramList.of(root)
        assertEquals(listOf("Space.exe", "language_setup.exe"), list.map { it.file.name })
        assertEquals(listOf(true, false), list.map { it.recommended })
    }

    /** The store lists the newest trailer first; for GTA V those are all about GTA Online. */
    @Test fun theGamesOwnTrailerWinsOverItsUpdates() {
        fun finder(game: String, vararg names: String) = ArtFinder("") { url, _ ->
            if ("GetItems" !in url) null else names.mapIndexed { i, n ->
                """{"trailer_name":"$n","adaptive_trailers":[{"cdn_path":"$i","encoding":"hls_h264"}]}"""
            }.joinToString(",", """{"response":{"store_items":[{"name":"$game","trailers":{"highlights":[""", """]}}]}}""")
        }
        fun chosen(game: String, vararg names: String) = finder(game, *names).trailers("1")!!.first!!.substringAfterLast('/').toInt()
        assertEquals(
            2,
            chosen("Grand Theft Auto V Legacy", "GTA Online: Agents of Sabotage", "Lowriders Trailer", "Grand Theft Auto V: First Person Experience", "Announce Teaser"),
        )
        assertEquals(0, chosen("Hollow Knight", "Release Trailer", "Hidden Dreams Free Content Pack 01"))
        assertEquals(1, chosen("Manor Lords", "A look at the village", "Launch Trailer"))
        assertEquals(0, chosen("Some Game Online", "Some Game Online Trailer", "Teaser"))
        // better an update's trailer than none
        assertEquals(0, chosen("Old Game", "Online update", "New DLC"))
    }

    @Test fun youTubeLinksAreRecognised() {
        for (link in listOf(
            "https://www.youtube.com/watch?v=QkkoHAzjnUs", "youtu.be/QkkoHAzjnUs?si=abc", " https://m.youtube.com/watch?app=m&v=QkkoHAzjnUs&t=3",
            "https://youtube.com/shorts/QkkoHAzjnUs", "https://www.youtube-nocookie.com/embed/QkkoHAzjnUs",
        )) assertEquals(link, "youtube:QkkoHAzjnUs", VideoLink.fromLink(link))
        for (other in listOf("", "QkkoHAzjnUs", "https://vimeo.com/123456789", "https://youtube.com/watch?v=short", "https://evil.example/youtu.be/QkkoHAzjnUs", "https://youtube.com/watch?v=QkkoHAzjnUsXX")) {
            assertNull(other, VideoLink.fromLink(other))
        }
        assertEquals("QkkoHAzjnUs", VideoLink.youTubeId("youtube:QkkoHAzjnUs"))
        assertNull(VideoLink.youTubeId("youtube:\"><script>"))
        assertNull(VideoLink.youTubeId("https://video.akamai.steamstatic.com/x.m3u8"))
    }

    @Test fun theUsersTrailerOutlivesNewPicturesOfTheSameGameOnly() {
        val store = LibraryStore(temp.newFolder("trailers"))
        val write: (List<String>, File) -> Boolean = { _, target ->
            target.parentFile!!.mkdirs()
            target.writeText("x")
            true
        }
        fun match(id: String) = ArtFinder.Match(ArtFinder.Source.STEAM, id, "T", null, listOf("c"), steamId = id, trailer = "store-$id")
        store.apply("g", match("1"), write)
        store.update("g") { it.copy(trailer = "youtube:QkkoHAzjnUs", trailerOwn = true) }
        store.apply("g", match("1"), write)
        assertEquals("youtube:QkkoHAzjnUs", store.read("g").trailer)
        store.apply("g", match("2"), write)
        assertEquals("store-2", store.read("g").trailer)
        assertFalse(store.read("g").trailerOwn)
    }

    @Test fun everyStoreVideoIsOfferedWithItsStill() {
        val finder = ArtFinder("") { url, _ ->
            if ("GetItems" !in url) null else """{"response":{"store_items":[{"name":"Game","trailers":{"highlights":[
              {"trailer_name":"GTA Online thing","adaptive_trailers":[{"cdn_path":"a","encoding":"hls_h264"}]},
              {"trailer_name":"Game Trailer","trailer_url_format":"steam/apps/9/${'$'}{FILENAME}","screenshot_medium":"s.jpg","adaptive_trailers":[{"cdn_path":"b","encoding":"hls_h264"}]},
              {"trailer_name":"No files"}]}}]}}"""
        }
        val videos = finder.videos("9")!!
        assertEquals(listOf("Game Trailer", "GTA Online thing"), videos.map { it.title })
        assertEquals("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/9/s.jpg", videos[0].picture)
        assertNull(videos[1].picture)
    }

    @Test fun onlyAThinBlackFrameAllRoundIsCutOff() {
        val white = -1
        val black = 0xFF000000.toInt()
        fun picture(left: Int, top: Int, right: Int, bottom: Int) = FrameTrim.find(200, 300) { x, y ->
            if (x < left || y < top || x >= 200 - right || y >= 300 - bottom) black else white
        }
        assertEquals(FrameTrim.Frame(6, 9, 5, 8), picture(6, 9, 5, 8))
        // dark artwork: thick above and below, or black on some sides only
        assertNull(picture(6, 40, 6, 40))
        assertNull(picture(0, 12, 0, 0))
        assertNull(picture(0, 0, 0, 0))
        assertNull(FrameTrim.find(200, 300) { _, _ -> black })
        // a logo's clear margin is not a frame
        assertNull(FrameTrim.find(200, 300) { x, _ -> if (x < 5) 0 else white })
    }

    @Test fun aLogoIsCutToItsLetteringAndOnlyAnEmptyBackgroundToItsPicture() {
        val white = -1
        val black = 0xFF000000.toInt()
        fun box(around: Int, left: Int, top: Int, right: Int, bottom: Int): (Int, Int) -> Int =
            { x, y -> if (x >= left && y >= top && x <= right && y <= bottom) white else around }
        assertEquals(FrameTrim.Frame(39, 19, 40, 20), FrameTrim.margins(200, 100, box(0, 40, 20, 159, 79), FrameTrim::ink))
        assertNull(FrameTrim.margins(200, 100, box(0, 0, 0, 199, 99), FrameTrim::ink))
        assertNull(FrameTrim.margins(200, 100, { _, _ -> 0 }, FrameTrim::ink))
        // three portraits on black fill little of their frame; dark art that reaches the edges stays whole
        assertEquals(FrameTrim.Frame(99, 19, 10, 20), FrameTrim.emptiness(200, 100, box(black, 100, 20, 189, 79)))
        assertNull(FrameTrim.emptiness(200, 100, box(black, 6, 2, 193, 97)))
    }

    @Test fun picturesOfAnEarlierMatchDoNotStayBehind() {
        val store = LibraryStore(temp.newFolder("library"))
        val write: (List<String>, File) -> Boolean = { urls, target ->
            val ok = urls.none { it == "missing" }
            if (ok) {
                target.parentFile!!.mkdirs()
                target.writeText(urls.first())
            }
            ok
        }
        val first = ArtFinder.Match(ArtFinder.Source.STEAM, "1", "One", 2001, listOf("c1"), heroes = listOf("h1"), logos = listOf("l1"), trailer = "t")
        assertTrue(store.apply("abc", first, write))
        assertEquals("h1", store.art("abc", LibraryStore.Art.HERO)!!.readText())
        val second = ArtFinder.Match(ArtFinder.Source.GOG, "2", "Two", null, listOf("c2"), logos = listOf("missing"))
        assertTrue(store.apply("abc", second, write))
        assertEquals("c2", store.art("abc", LibraryStore.Art.COVER)!!.readText())
        assertNull(store.art("abc", LibraryStore.Art.HERO))
        assertNull(store.art("abc", LibraryStore.Art.LOGO))
        assertNull(store.read("abc").trailer)
        // a match with no cover at all changes nothing
        assertFalse(store.apply("abc", ArtFinder.Match(ArtFinder.Source.STEAM, "3", "Three", null, listOf("missing")), write))
        assertEquals("Two", store.read("abc").title)
        assertEquals("c2", store.art("abc", LibraryStore.Art.COVER)!!.readText())
    }

    @Test fun theStoresAssetListGivesWideArtAndTrailers() {
        val finder = ArtFinder("") { url, _ ->
            if ("GetItems" !in url) null else """{"response":{"store_items":[{
              "assets":{"asset_url_format":"steam/apps/7/${'$'}{FILENAME}?t=1","main_capsule":"abc/capsule_616x353.jpg","library_capsule_2x":"def/library_600x900_2x.jpg","library_hero":"library_hero.jpg"},
              "trailers":{"highlights":[{"microtrailer":[{"filename":"7/1/m.webm","type":"video/webm"},{"filename":"7/1/m.mp4","type":"video/mp4"}],
              "adaptive_trailers":[{"cdn_path":"7/1/dash.mpd","encoding":"dash_h264"},{"cdn_path":"7/1/hls.m3u8","encoding":"hls_h264"}]}]}}]}}"""
        }
        val match = finder.complete(ArtFinder.Match(ArtFinder.Source.STEAM, "7", "Seven", null, listOf("own"), steamId = "7"))
        assertEquals("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/7/abc/capsule_616x353.jpg?t=1", match.wides.first())
        assertEquals("https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/7/def/library_600x900_2x.jpg?t=1", match.covers.first())
        assertEquals("https://video.akamai.steamstatic.com/store_trailers/7/1/hls.m3u8", match.trailer)
        assertEquals("https://video.akamai.steamstatic.com/store_trailers/7/1/m.mp4", match.clip)
    }

    @Test fun anOlderGamesTrailerIsAmongTheOthers() {
        val finder = ArtFinder("") { url, _ ->
            if ("GetItems" !in url) null else """{"response":{"store_items":[{"trailers":{"other_trailers":[
              {"adaptive_trailers":[{"cdn_path":"8/2/hls.m3u8","encoding":"hls_h264"}]}]}}]}}"""
        }
        val match = finder.complete(ArtFinder.Match(ArtFinder.Source.STEAM, "8", "Eight", null, listOf("own"), steamId = "8"))
        assertEquals("https://video.akamai.steamstatic.com/store_trailers/8/2/hls.m3u8", match.trailer)
    }
}
