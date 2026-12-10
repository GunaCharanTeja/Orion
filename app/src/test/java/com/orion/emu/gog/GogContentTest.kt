package com.orion.emu.gog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GogContentTest {
    private val h1 = "0123456789abcdef0123456789abcdef"
    private val h2 = "fedcba9876543210fedcba9876543210"
    private val h3 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val h4 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    @Test fun newestBuildIsThePublicGenerationTwoOne() {
        val reply = """{"items":[
            {"build_id":"1","generation":2,"branch":"beta","link":"https://cdn.gog.com/content-system/v2/meta/aa/bb/aabb"},
            {"build_id":"22","generation":2,"branch":null,"version_name":" 1.2 ","link":"https://cdn.gog.com/content-system/v2/meta/01/23/$h1"},
            {"build_id":"3","generation":1}]}"""
        val b = GogContent.newestBuild(reply)
        assertEquals("22", b.id); assertEquals("1.2", b.version)
    }

    @Test fun onlyGenerationOneSaysSo() {
        try { GogContent.newestBuild("""{"items":[{"build_id":"3","generation":1}]}"""); fail() } catch (e: GogContentException) { assertTrue(e.why.contains("older kind")) }
        try { GogContent.newestBuild("""{"items":[]}"""); fail() } catch (e: GogContentException) { assertTrue(e.why.contains("no Windows download")) }
    }

    @Test fun aCdnOutsideGogIsReadFromGogsOwnHost() {
        val outside = "https://gog-cdn.gcdn.co/content-system/v2/meta/01/23/$h1"
        assertEquals("https://cdn.gog.com/content-system/v2/meta/01/23/$h1", GogContent.gogHostLink(outside))
        assertNull(GogContent.gogHostLink("https://gog-cdn.gcdn.co/content-system/v2/meta/ff/23/$h1"))
        assertNull(GogContent.gogHostLink("http://gog-cdn.gcdn.co/content-system/v2/meta/01/23/$h1"))
        assertNull(GogContent.gogHostLink("$outside?x=1"))
        val reply = """{"items":[{"build_id":"5","generation":2,"link":"$outside"}]}"""
        assertEquals("https://cdn.gog.com/content-system/v2/meta/01/23/$h1", GogContent.newestBuild(reply).link)
    }

    private val manifest = """{"version":2,"baseProductId":"100","buildId":"9","installDirectory":"My Game","dependencies":["MSVC2015"],
        "depots":[
          {"manifest":"$h1","productId":"100","languages":["*"],"osBitness":["64"],"size":10},
          {"manifest":"$h2","productId":"100","languages":["en-US"],"size":5},
          {"manifest":"$h3","productId":"100","languages":["de-DE"],"size":5},
          {"manifest":"$h4","productId":"100","languages":["*"],"osBitness":["32"],"size":10},
          {"manifest":"cccccccccccccccccccccccccccccccc","productId":"200","languages":["*"]}]}"""

    @Test fun depotsAreChosenByLanguageAndBitness() {
        val m = GogContent.parseBuildManifest(manifest)
        assertEquals("My Game", m.installDirectory); assertEquals(listOf("MSVC2015"), m.dependencies)
        assertEquals(listOf(h1, h2), GogContent.depots(m, setOf("100"), "en-US").map { it.manifest })
        assertEquals(listOf(h1, h3), GogContent.depots(m, setOf("100"), "de-DE").map { it.manifest })
        assertEquals(3, GogContent.depots(m, setOf("100", "200"), "en-US").size)
    }

    @Test fun aBuildWithoutSixtyFourBitDepotsTakesThirtyTwo() {
        val m = GogContent.parseBuildManifest("""{"version":2,"baseProductId":"1","depots":[{"manifest":"$h1","productId":"1","languages":["*"],"osBitness":["32"]}]}""")
        assertEquals(listOf(h1), GogContent.depots(m, setOf("1"), "*").map { it.manifest })
    }

    @Test fun badManifestsAreRefused() {
        for (bad in listOf("{}", """{"version":1,"baseProductId":"1","depots":[]}""", """{"version":2,"baseProductId":"x","depots":[]}""",
            """{"version":2,"baseProductId":"1","depots":[{"manifest":"short","productId":"1"}]}""")) {
            try { GogContent.parseBuildManifest(bad); fail(bad) } catch (_: GogContentException) {}
        }
    }

    @Test fun languageFollowsThePhone() {
        val offered = listOf("en-US", "de-DE", "zh-Hans", "fr")
        assertEquals("de-DE", GogContent.language(offered, listOf("de-AT", "en")))
        assertEquals("zh-Hans", GogContent.language(offered, listOf("zh-Hans-CN")))
        assertEquals("fr", GogContent.language(offered, listOf("fr-CA")))
        assertEquals("en-US", GogContent.language(offered, listOf("ja")))
        assertEquals("en-GB", GogContent.language(listOf("pl", "en-GB"), emptyList()))
        assertEquals("pl", GogContent.language(listOf("pl", "ru"), emptyList()))
        assertEquals("*", GogContent.language(listOf("*"), listOf("de")))
    }

    @Test fun unsafePathsAreRefused() {
        assertEquals("a/b.dll", GogContent.safePath("a\\b.dll"))
        assertNull(GogContent.safePath("../evil")); assertNull(GogContent.safePath("a/../../evil")); assertNull(GogContent.safePath("/abs"))
        assertNull(GogContent.safePath("C:\\x")); assertNull(GogContent.safePath("")); assertNull(GogContent.safePath("a/./b"))
    }

    @Test fun depotFilesComeFromChunksAndFromTheSmallFilesContainer() {
        val reply = """{"depot":{
          "smallFilesContainer":{"chunks":[
            {"md5":"$h1","compressedMd5":"$h2","size":100,"compressedSize":50},
            {"md5":"$h3","compressedMd5":"$h4","size":100,"compressedSize":50}]},
          "items":[
            {"type":"DepotDirectory","path":"data"},
            {"type":"DepotFile","path":"game.exe","md5":"$h1","chunks":[
               {"md5":"$h1","compressedMd5":"$h2","size":70,"compressedSize":30},{"md5":"$h3","compressedMd5":"$h4","size":30,"compressedSize":20}]},
            {"type":"DepotFile","path":"data\\small.txt","sfcRef":{"offset":90,"size":30}},
            {"type":"DepotFile","path":"setup.exe","flags":["support"],"chunks":[{"md5":"$h1","compressedMd5":"$h2","size":1,"compressedSize":1}]},
            {"type":"DepotLink","path":"link"},
            {"type":"DepotFile","path":"empty.txt","size":0}]}}"""
        val d = GogContent.parseDepot(reply, "100")
        assertEquals(listOf("data"), d.directories)
        assertEquals(1, d.skippedSupport); assertEquals(1, d.skippedLinks)
        assertEquals(listOf("game.exe", "data/small.txt", "empty.txt"), d.files.map { it.path })
        val exe = d.files[0]
        assertEquals(100L, exe.size); assertEquals(2, exe.parts.size); assertEquals(70L, exe.parts[1].fileOffset)
        val small = d.files[1]
        assertEquals(30L, small.size)
        // bytes 90..120 of the container: 10 from the first chunk (offset 90), 20 from the second (offset 0)
        assertEquals(2, small.parts.size)
        assertEquals(90L, small.parts[0].chunkOffset); assertEquals(10L, small.parts[0].length); assertEquals(0L, small.parts[0].fileOffset)
        assertEquals(0L, small.parts[1].chunkOffset); assertEquals(20L, small.parts[1].length); assertEquals(10L, small.parts[1].fileOffset)
        assertEquals(0L, d.files[2].size)
    }

    @Test fun aDepotWithAnUnsafeNameOrUnknownTypeIsRefused() {
        val unsafe = """{"depot":{"items":[{"type":"DepotFile","path":"../x","chunks":[{"md5":"$h1","compressedMd5":"$h2","size":1,"compressedSize":1}]}]}}"""
        try { GogContent.parseDepot(unsafe, "1"); fail() } catch (_: GogContentException) {}
        try { GogContent.parseDepot("""{"depot":{"items":[{"type":"Wat","path":"x"}]}}""", "1"); fail() } catch (_: GogContentException) {}
        try { GogContent.parseDepot("""{"depot":{"items":[{"type":"DepotFile","path":"x","sfcRef":{"offset":0,"size":5}}]}}""", "1"); fail() } catch (_: GogContentException) {}
    }

    @Test fun secureLinksAreOrderedAndFilled() {
        val reply = """{"urls":[
          {"url_format":"https://slow.example/{path}?t={token}","priority":1,"fallback_only":true,"parameters":{"path":"/p","token":"T1"}},
          {"url_format":"https://fast.example/{path}?t={token}","priority":5,"parameters":{"path":"/q","token":"T2","expires_at":9999999999}},
          {"url_format":"https://old.example/{path}","supports_generation":[1],"parameters":{"path":"/z"}}]}"""
        val link = GogContent.parseSecureLink(reply, 0)
        assertEquals(2, link.endpoints.size)
        assertEquals("https://fast.example//q/01/23/$h1?t=T2", GogContent.chunkUrl(link.endpoints[0], h1))
        assertTrue(link.expires <= 3_600_000)
        assertNull(GogContent.chunkUrl(link.endpoints[0], "nothash"))
        assertNull(GogContent.chunkUrl(GogContent.Endpoint("http://x/{path}", mapOf("path" to ""), 0, false), h1))
        assertNull(GogContent.chunkUrl(GogContent.Endpoint("https://x/{path}/{missing}", mapOf("path" to ""), 0, false), h1))
        try { GogContent.parseSecureLink("""{"urls":[]}""", 0); fail() } catch (_: GogContentException) {}
    }

    @Test fun thePlayTaskIsThePrimaryProgram() {
        val info = """{"playTasks":[
            {"category":"document","type":"FileTask","path":"manual.pdf"},
            {"category":"game","type":"FileTask","isPrimary":true,"path":"bin\\game.exe","arguments":" -windowed ","workingDir":"bin"},
            {"category":"game","type":"URLTask","link":"https://x"}]}"""
        val t = GogContent.playTask(info)!!
        assertEquals("bin/game.exe", t.path); assertEquals("-windowed", t.arguments); assertEquals("bin", t.workingDirectory)
        assertEquals("a.exe", GogContent.playTask("""{"playTasks":[{"category":"game","path":"a.exe"}]}""")!!.path)
        assertNull(GogContent.playTask("""{"playTasks":[{"isPrimary":true,"path":"../evil.exe"}]}"""))
        assertNull(GogContent.playTask("""{"playTasks":[]}"""))
        assertNull(GogContent.playTask("nope"))
        assertFalse(GogContent.validHash("ABCDEF"))
        assertNotNull(t)
    }

    @Test fun buildManifestNamesItsProductsAndSizesItsDepots() {
        val reply = """{"version":2,"baseProductId":"100","buildId":"7","installDirectory":"Quest",
            "products":[{"productId":"100","name":"Quest"},{"productId":"200","name":" Quest: Map Pack "}],
            "depots":[{"productId":"100","languages":["*"],"size":1000,"compressedSize":400,"manifest":"$h1"},
                      {"productId":"200","languages":["*"],"size":50,"compressedSize":20,"manifest":"$h2"}]}"""
        val m = GogContent.parseBuildManifest(reply)
        assertEquals("Quest: Map Pack", m.names["200"])
        assertEquals(400L, m.depots[0].packed); assertEquals(50L, m.depots[1].size)
        // the game alone, or with the DLC it is installed with
        assertEquals(listOf("100"), GogContent.depots(m, setOf("100"), "*").map { it.product })
        assertEquals(listOf("100", "200"), GogContent.depots(m, setOf("100", "200"), "*").map { it.product })
    }

    @Test fun ownedListKeepsOnlyIds() {
        assertEquals(setOf("1", "22"), GogContent.parseOwned("""{"owned":[1,22,"x y","../3"]}"""))
        try { GogContent.parseOwned("{}"); fail() } catch (e: GogContentException) { }
    }
}
