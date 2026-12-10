package com.orion.emu.epic

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun sha1(b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(b)

private fun zlib(b: ByteArray) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(b) } }.toByteArray()

/** Builds Epic's binary data the way Epic lays it out, so that the readers can be run on it without a network. */
private class Writer {
    val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v) }
    fun u32(v: Long) = apply { for (i in 0 until 4) out.write(((v shr (8 * i)) and 0xff).toInt()) }
    fun i64(v: Long) = apply { for (i in 0 until 8) out.write(((v shr (8 * i)) and 0xff).toInt()) }
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun string(s: String) = apply {
        if (s.isEmpty()) return u32(0)
        val b = s.toByteArray()
        u32(b.size + 1L).raw(b).u8(0)
    }
    fun guid(g: EpicGuid) = apply { u32(g.a.toLong() and 0xffffffffL).u32(g.b.toLong() and 0xffffffffL).u32(g.c.toLong() and 0xffffffffL).u32(g.d.toLong() and 0xffffffffL) }
    fun bytes() = out.toByteArray()
}

private fun section(version: Int, body: ByteArray) = Writer().u32(5L + body.size).u8(version).raw(body).bytes()

private class TestChunk(val index: Int, val data: ByteArray, val compress: Boolean = true) {
    val guid = EpicGuid(0x11111111 + index, 0x22222222, 0x33333333, index)
    val rolling = 0x1000L + index
    val group = index % 100
    val file: ByteArray by lazy {
        val body = if (compress) zlib(data) else data
        val header = Writer().u32(0xB1FE3AA2L).u32(2).u32(62).u32(body.size.toLong()).guid(guid).i64(rolling).u8(if (compress) 1 else 0).raw(sha1(data)).u8(1).bytes()
        header + body
    }
}

private class TestFile(val name: String, val data: ByteArray, val parts: List<Triple<TestChunk, Int, Int>>)

private fun binaryManifest(files: List<TestFile>, chunks: List<TestChunk>, level: Int = 21, stored: Int = 1, tamper: Boolean = false): ByteArray {
    val meta = Writer().u32(level.toLong()).u8(0).u32(0).string("App").string("1.2.3").string("Game/Bin/game.exe").string("-nolauncher")
        .u32(0).string("").string("").string("").bytes()
    val list = Writer().u32(chunks.size.toLong())
    chunks.forEach { list.guid(it.guid) }
    chunks.forEach { list.i64(it.rolling) }
    chunks.forEach { list.raw(sha1(it.data)) }
    chunks.forEach { list.u8(it.group) }
    chunks.forEach { list.u32(it.data.size.toLong()) }
    chunks.forEach { list.i64(it.file.size.toLong()) }
    val fl = Writer().u32(files.size.toLong())
    files.forEach { fl.string(it.name) }
    files.forEach { fl.string("") }
    files.forEach { fl.raw(sha1(it.data)) }
    files.forEach { fl.u8(0) }
    files.forEach { fl.u32(0) }
    files.forEach { f ->
        fl.u32(f.parts.size.toLong())
        f.parts.forEach { (c, offset, size) -> fl.u32(28).guid(c.guid).u32(offset.toLong()).u32(size.toLong()) }
    }
    val body = section(1, meta) + section(0, list.bytes()) + section(0, fl.bytes()) + section(0, Writer().u32(0).bytes())
    val shaOf = sha1(body).also { if (tamper) it[0] = (it[0] + 1).toByte() }
    val packed = if (stored and 1 != 0) zlib(body) else body
    return Writer().u32(0x44BEC00CL).u32(41).u32(body.size.toLong()).u32(packed.size.toLong()).raw(shaOf).u8(stored).u32(level.toLong()).raw(packed).bytes()
}

class EpicManifestTest {
    private val c1 = TestChunk(1, ByteArray(1000) { (it % 251).toByte() })
    private val c2 = TestChunk(2, ByteArray(500) { (it * 3 % 256).toByte() }, compress = false)
    private val big = ByteArray(1200) { (it % 251).toByte() }.let { it.copyOfRange(0, 1000) + ByteArray(200) { i -> (i * 3 % 256).toByte() } }
    private val game = TestFile("Game/Bin/game.exe", big, listOf(Triple(c1, 0, 1000), Triple(c2, 0, 200)))
    private val small = TestFile("readme.txt", c2.data.copyOfRange(200, 300), listOf(Triple(c2, 200, 100)))

    @Test fun readsABinaryManifest() {
        val m = EpicManifest.parse(binaryManifest(listOf(game, small), listOf(c1, c2)))
        assertEquals("1.2.3", m.buildVersion)
        assertEquals("Game/Bin/game.exe", m.launchExe)
        assertEquals("-nolauncher", m.launchCommand)
        assertEquals(2, m.chunks.size)
        assertEquals(2, m.files.size)
        assertEquals(1200L, m.files[0].size)
        assertEquals(1300L, m.totalBytes)
        assertEquals(c1.file.size + c2.file.size.toLong(), m.downloadBytes)
        assertEquals("ChunksV4/01/0000000000001001_${c1.guid.hex}.chunk", m.chunkPath(m.chunks[0]))
        assertTrue(EpicContent.validLocator(m.chunkPath(m.chunks[0])))
    }

    @Test fun readsAnUnpackedManifest() {
        val m = EpicManifest.parse(binaryManifest(listOf(small), listOf(c2), stored = 0))
        assertEquals(1, m.files.size)
    }

    @Test fun chunkDirectoryFollowsTheLevel() {
        val old = EpicManifest.parse(binaryManifest(listOf(small), listOf(c2), level = 10))
        assertTrue(old.chunkPath(old.chunks[0]).startsWith("ChunksV3/"))
        val older = EpicManifest.parse(binaryManifest(listOf(small), listOf(c2), level = 3))
        assertTrue(older.chunkPath(older.chunks[0]).startsWith("ChunksV2/"))
    }

    @Test fun refusesWhatItCannotTrust() {
        fun fails(data: ByteArray, part: String) = try { EpicManifest.parse(data); fail("accepted") } catch (e: EpicManifestException) { assertTrue(e.why, e.why.contains(part, ignoreCase = true) || part.isEmpty()) }
        fails(binaryManifest(listOf(small), listOf(c2), tamper = true), "")
        fails(binaryManifest(listOf(small), listOf(c2), level = 22), "newer")
        fails(binaryManifest(listOf(small), listOf(c2), stored = 3), "encrypted")
        fails(ByteArray(100), "")
        val good = binaryManifest(listOf(game), listOf(c1, c2))
        fails(good.copyOf(good.size - 10), "")
    }

    @Test fun refusesAPartPastItsChunk() {
        val bad = TestFile("x.bin", ByteArray(2000), listOf(Triple(c2, 0, 2000)))
        try { EpicManifest.parse(binaryManifest(listOf(bad), listOf(c2))); fail("accepted") } catch (e: EpicManifestException) { /* expected */ }
    }

    @Test fun readsTheJsonManifest() {
        fun blob(n: Long, bytes: Int = 4) = (0 until bytes).joinToString("") { "%03d".format((n shr (8 * it)) and 0xff) }
        fun key(g: EpicGuid) = g.hex.lowercase()
        // the JSON form writes GUIDs as four big-endian words, so the test's GUID goes through the same words
        val guid = "0A0B0C0D0E0F10111213141516171819"
        val json = JSONObject()
            .put("ManifestFileVersion", blob(13)).put("bIsFileData", false).put("AppNameString", "App").put("BuildVersionString", "0.9")
            .put("LaunchExeString", "run.exe").put("LaunchCommand", "")
            .put("ChunkFilesizeList", JSONObject().put(guid, blob(900)))
            .put("ChunkHashList", JSONObject().put(guid, blob(77, 8)))
            .put("DataGroupList", JSONObject().put(guid, blob(5, 1)))
            .put("ChunkShaList", JSONObject().put(guid, "00112233445566778899aabbccddeeff00112233"))
            .put("FileManifestList", JSONArray().put(JSONObject().put("Filename", "run.exe").put("FileHash", sha1(ByteArray(10)).joinToString("") { "%03d".format(it.toInt() and 0xff) })
                .put("FileChunkParts", JSONArray().put(JSONObject().put("Guid", guid).put("Offset", blob(0)).put("Size", blob(10))))))
        val m = EpicManifest.parse(json.toString().toByteArray())
        assertEquals("0.9", m.buildVersion)
        assertEquals(13, m.featureLevel)
        assertEquals(1, m.chunks.size)
        assertEquals(900L, m.chunks[0].fileSize)
        assertEquals(1L shl 20, m.chunks[0].window)
        assertEquals(77L, m.chunks[0].rollingHash)
        assertEquals(5, m.chunks[0].group)
        assertEquals(10L, m.files[0].size)
        assertEquals(0x0A0B0C0D, m.chunks[0].guid.a)
    }

    @Test fun jsonBlobsAreChecked() {
        assertArrayEquals(byteArrayOf(12, -1), EpicManifest.jsonBlob("012255"))
        for (bad in listOf("12", "256", "abc", null)) try { EpicManifest.jsonBlob(bad); fail("accepted $bad") } catch (e: EpicManifestException) { /* expected */ }
    }

    @Test fun decodesChunkFiles() {
        assertArrayEquals(c1.data, EpicContent.decodeChunk(c1.file, 1000))
        assertArrayEquals(c2.data, EpicContent.decodeChunk(c2.file, 500))
        for (window in listOf(999L, 1001L)) try { EpicContent.decodeChunk(c1.file, window); fail("accepted") } catch (e: IOException) { /* expected */ }
        val bad = c1.file.copyOf().also { it[0] = 0 }
        try { EpicContent.decodeChunk(bad, 1000); fail("accepted") } catch (e: IOException) { /* expected */ }
        val encrypted = c1.file.copyOf().also { it[40] = 3 }
        try { EpicContent.decodeChunk(encrypted, 1000); fail("accepted") } catch (e: IOException) { assertTrue(e.message!!.contains("encrypted")) }
    }
}

class EpicAuthTest {
    @Test fun readsTheRedirectPage() {
        assertEquals(EpicAuth.Page.Code("0123456789abcdef0123456789abcdef"), EpicAuth.page("""{"redirectUrl":"x","authorizationCode":"0123456789abcdef0123456789abcdef","sid":null}"""))
        assertEquals(EpicAuth.Page.Code("0123456789abcdef0123456789abcdef"), EpicAuth.page("""<html><body><pre>{"authorizationCode":"0123456789abcdef0123456789abcdef"}</pre></body></html>"""))
        assertTrue(EpicAuth.page("""{"errorCode":"errors.com.epicgames.account.corrective_action_required","correctiveAction":"PRIVACY_POLICY_ACCEPTANCE"}""") is EpicAuth.Page.Corrective)
        assertEquals(EpicAuth.Page.Other, EpicAuth.page("""{"authorizationCode":"short"}"""))
        assertEquals(EpicAuth.Page.Other, EpicAuth.page("not json"))
        assertEquals(EpicAuth.Page.Code("0123456789abcdef0123456789abcdef"), EpicAuth.page("""{"redirectUrl":"http://localhost/launcher/authorized?code=0123456789abcdef0123456789abcdef"}"""))
        assertEquals(EpicAuth.Page.Other, EpicAuth.page("""{"redirectUrl":"https://evil.example/?code=0123456789abcdef0123456789abcdef"}"""))
        assertEquals(EpicAuth.Page.Other, EpicAuth.page("""{"redirectUrl":"http://localhost/?code=0123456789abcdef0123456789abcdef&code=0123456789abcdef0123456789abcde0"}"""))
        assertEquals("UNKNOWN", EpicAuth.sanitizedAction("<script>"))
    }

    @Test fun parsesManualBrowserInput() {
        val code = "0123456789abcdef0123456789abcdef"
        assertEquals(EpicAuth.Page.Code(code), EpicAuth.parseInput("  $code  "))
        assertEquals(EpicAuth.Page.Code(code), EpicAuth.parseInput("""{"redirectUrl":null,"authorizationCode":"$code","sid":null}"""))
        assertEquals(EpicAuth.Page.Code(code), EpicAuth.parseInput("http://localhost/authorized?code=$code"))
        assertTrue(EpicAuth.parseInput("""{"correctiveAction":"PRIVACY_POLICY_ACCEPTANCE"}""") is EpicAuth.Page.Corrective)
        assertEquals(EpicAuth.Page.Other, EpicAuth.parseInput("short"))
    }

    @Test fun onlyTheRedirectPageIsRead() {
        assertTrue(EpicAuth.isRedirectPage("https://www.epicgames.com/id/api/redirect?clientId=x&responseType=code"))
        assertFalse(EpicAuth.isRedirectPage("http://www.epicgames.com/id/api/redirect"))
        assertFalse(EpicAuth.isRedirectPage("https://www.epicgames.com.evil.example/id/api/redirect"))
        assertFalse(EpicAuth.isRedirectPage("https://evil.example/id/api/redirect"))
        assertFalse(EpicAuth.isRedirectPage("https://www.epicgames.com/id/login"))
        assertFalse(EpicAuth.isRedirectPage("https://user@www.epicgames.com/id/api/redirect"))
    }

    @Test fun buildsRequests() {
        assertTrue(EpicAuth.loginUrl.startsWith("https://www.epicgames.com/id/login?redirectUrl=https%3A%2F%2Fwww.epicgames.com%2Fid%2Fapi%2Fredirect"))
        assertEquals("grant_type=authorization_code&code=abc&token_type=eg1", EpicAuth.tokenBody("abc"))
        assertEquals("grant_type=refresh_token&refresh_token=a%2Bb&token_type=eg1", EpicAuth.refreshBody("a+b"))
        assertTrue(EpicAuth.basicAuthorization.startsWith("basic "))
    }

    @Test fun readsTokens() {
        val reply = """{"access_token":"aaaaaaaaaaaa","refresh_token":"rrrrrrrrrrrr","expires_in":7200,"account_id":"0123456789abcdef","displayName":"Ada"}"""
        val t = EpicAuth.tokens(reply, 1_000_000)!!
        assertEquals("aaaaaaaaaaaa", t.access)
        assertEquals(1_000_000 + 7_200_000L, t.accessExpires)
        assertEquals("Ada", t.displayName)
        assertFalse(t.needsRefresh(1_000_000))
        assertTrue(t.needsRefresh(1_000_000 + 7_200_000L - 1000))
        val refreshed = EpicAuth.tokens("""{"access_token":"bbbbbbbbbbbb","expires_in":3600}""", 5, t)!!
        assertEquals("rrrrrrrrrrrr", refreshed.refresh)
        assertEquals("Ada", refreshed.displayName)
        assertEquals("0123456789abcdef", refreshed.accountId)
        assertNull(EpicAuth.tokens("""{"access_token":"x"}""", 0))
        assertNull(EpicAuth.tokens("nonsense", 0))
        assertEquals(t.access, EpicAuth.Tokens.fromJson(t.toJson())!!.access)
        assertFalse(t.toString().contains("aaaaaaaa"))
    }

    @Test fun trustsOnlyEpicHosts() {
        assertTrue(EpicAuth.trusted("https://launcher-public-service-prod06.ol.epicgames.com/x"))
        assertTrue(EpicAuth.trusted("https://epicgames-download1.akamaized.net".replace("epicgames-download1.akamaized.net", "cdn1.epicgamescdn.com")))
        assertFalse(EpicAuth.trusted("https://epicgames.com.evil.example/"))
        assertFalse(EpicAuth.trusted("http://epicgames.com/"))
        assertFalse(EpicAuth.trusted(null))
    }
}

class EpicCatalogTest {
    @Test fun readsLibraryPages() {
        val page = EpicCatalog.parseLibraryPage(
            """{"records":[
                {"appName":"Sugar","namespace":"abc","catalogItemId":"cat1","sandboxType":"PUBLIC"},
                {"appName":"UE_Tool","namespace":"ue","catalogItemId":"cat2"},
                {"appName":"Private","namespace":"abc","catalogItemId":"cat3","sandboxType":"PRIVATE"},
                {"appName":"bad name!","namespace":"abc","catalogItemId":"cat4"}],
              "responseMetadata":{"nextCursor":"CUR1"}}""",
        )!!
        assertEquals(listOf("Sugar"), page.records.map { it.appName })
        assertEquals("CUR1", page.next)
        assertNull(EpicCatalog.parseLibraryPage("""{"records":[]}""")!!.next)
        assertNull(EpicCatalog.parseLibraryPage("nonsense"))
        assertTrue(EpicCatalog.libraryUrl("a b").endsWith("&cursor=a%20b"))
    }

    @Test fun classifiesCatalogEntries() {
        val bulk = EpicCatalog.parseBulk(
            """{
              "cat1":{"id":"cat1","title":"Sugar Game","categories":[{"path":"games"},{"path":"applications"}],"releaseInfo":[{"platform":["Windows","Mac"]}],
                "keyImages":[{"type":"DieselGameBoxTall","url":"http://cdn1.epicgames.com/tall.jpg","width":600,"height":800},{"type":"DieselGameBox","url":"https://cdn1.epicgames.com/wide.jpg","width":1920,"height":1080}],
                "customAttributes":{"FolderName":{"type":"STRING","value":"SugarGame"},"CanRunOffline":{"type":"STRING","value":"true"},"OwnershipToken":{"type":"STRING","value":"false"}}},
              "cat2":{"id":"cat2","title":"Sugar DLC","mainGameItem":{"id":"cat1"},"categories":[{"path":"addons"}]},
              "cat3":{"id":"cat3","title":"Mac only","releaseInfo":[{"platform":["Mac"]}],"categories":[{"path":"games"}]},
              "cat4":{"id":"cat4","title":"Other Launcher","customAttributes":{"ThirdPartyManagedProvider":{"type":"STRING","value":"Origin"}}},
              "cat5":{"id":"cat5","title":"A Mod","categories":[{"path":"mods"}]},
              "cat6":{"id":"cat6"}}""",
        )
        assertEquals(EpicItem.Kind.GAME, bulk["cat1"]!!.kind)
        assertEquals("https://cdn1.epicgames.com/tall.jpg", bulk["cat1"]!!.tall)
        assertEquals("https://cdn1.epicgames.com/wide.jpg", bulk["cat1"]!!.wide)
        assertEquals("SugarGame", bulk["cat1"]!!.folderName)
        assertEquals(true, bulk["cat1"]!!.canRunOffline)
        assertEquals(false, bulk["cat1"]!!.ownershipToken)
        assertEquals(EpicItem.Kind.DLC, bulk["cat2"]!!.kind)
        assertEquals(EpicItem.Kind.NOT_WINDOWS, bulk["cat3"]!!.kind)
        assertEquals("Origin", bulk["cat4"]!!.thirdParty)
        assertEquals(EpicItem.Kind.MOD, bulk["cat5"]!!.kind)
        assertNull(bulk["cat6"])
        assertTrue(EpicItem("a", "n", "c", bulk["cat1"]!!.kind).listed)
        assertFalse(EpicItem("a", "n", "c", EpicItem.Kind.DLC).listed)
    }

    @Test fun picturesKeepOnlyHttps() {
        assertNull(EpicCatalog.imageUrl("ftp://x/y"))
        assertNull(EpicCatalog.imageUrl("https://user:pw@x.example/y"))
        assertEquals("https://x.example/y.jpg", EpicCatalog.imageUrl("http://x.example/y.jpg"))
    }
}

/** An Epic in memory with one small game, so that the whole install can be run without a network or an account. */
private class FakeEpic : EpicSource {
    val chunkFetches = AtomicInteger()
    val firstChunkFetches = AtomicInteger()
    var corrupt = false
    var manifestHashWrong = false

    val exeData = ByteArray(1_500) { (it * 7 % 251).toByte() }
    val readme = "hello from a small file".toByteArray()
    val chunkA = TestChunk(1, exeData.copyOfRange(0, 1000))
    val chunkB = TestChunk(2, exeData.copyOfRange(1000, 1500) + readme)
    val chunks = listOf(chunkA, chunkB)
    val exe = TestFile("Game/Bin/game.exe", exeData, listOf(Triple(chunkA, 0, 1000), Triple(chunkB, 0, 500)))
    val note = TestFile("Docs/readme.txt", readme, listOf(Triple(chunkB, 500, readme.size)))
    val empty = TestFile("Game/empty.dat", ByteArray(0), emptyList())
    val manifestFile by lazy { binaryManifest(listOf(exe, note, empty), chunks) }

    private fun hash() = if (manifestHashWrong) "0".repeat(40) else EpicManifest.hex(sha1(manifestFile))

    override fun api(url: String, limit: Int): String = when {
        url.contains("/assets/v2/platform/Windows/namespace/ns/catalogItem/cat/app/App/label/Live") ->
            """{"elements":[{"buildVersion":"1.2.3","hash":"${hash()}","manifests":[
                {"uri":"https://down1.example.com/Builds/App/abc.manifest","queryParams":[{"name":"token","value":"a b"}]},
                {"uri":"http://down2.example.com/Builds/App/abc.manifest","queryParams":[]}]}]}"""
        else -> throw EpicHttpException(404)
    }

    override fun file(url: String, limit: Int): ByteArray {
        if (url.startsWith("https://down1.example.com/Builds/App/abc.manifest?token=a%20b")) return manifestFile
        if (url.startsWith("https://down2.example.com/Builds/App/abc.manifest")) return manifestFile
        for (c in chunks) if (url.endsWith("/" + "ChunksV4/%02d/%016X_%s.chunk".format(c.group, c.rolling, c.guid.hex))) {
            chunkFetches.incrementAndGet()
            if (c === chunkA && !url.startsWith("https://down1.example.com")) firstChunkFetches.incrementAndGet()
            // the first host refuses, so that the fallback is run
            if (url.startsWith("https://down1.example.com")) throw EpicHttpException(403)
            return if (corrupt) c.file.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() } else c.file
        }
        throw EpicHttpException(404)
    }
}

class EpicInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun plansAGame() {
        val epic = FakeEpic()
        val plan = EpicInstaller(epic).plan("App", "ns", "cat", "My: Game", "MyGame")
        assertEquals("1.2.3", plan.buildVersion)
        assertEquals("MyGame", plan.folder)
        assertEquals(listOf("Game/Bin/game.exe", "Docs/readme.txt", "Game/empty.dat"), plan.files.map { it.path })
        assertEquals(1523L, plan.totalBytes)
        assertEquals("Game/Bin/game.exe", plan.program)
        assertEquals(listOf("https://down1.example.com/Builds/App", "https://down2.example.com/Builds/App"), plan.bases)
        assertNull(plan.antiCheat)
    }

    @Test fun installsAGameByteForByte() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 2, progress = { synchronized(seen) { seen += it } })
        assertArrayEquals(epic.exeData, File(target, "Game/Bin/game.exe").readBytes())
        assertArrayEquals(epic.readme, File(target, "Docs/readme.txt").readBytes())
        assertEquals(0L, File(target, "Game/empty.dat").length())
        assertEquals(plan.totalBytes, seen.max())
        assertTrue(target.walkTopDown().none { it.name.endsWith(".orion-part") })
        assertTrue(File(target, EpicInstaller.JOURNAL).readLines().first().startsWith("build:"))
    }

    @Test fun goesOnFromTheJournal() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        installer.install(plan, target, threads = 1)
        val before = epic.chunkFetches.get()
        installer.install(plan, target, threads = 1)
        assertEquals(before, epic.chunkFetches.get())
        // a file lost since is fetched again, and only that one
        File(target, "Docs/readme.txt").delete()
        val journal = File(target, EpicInstaller.JOURNAL)
        journal.writeText(journal.readLines().filter { it != "Docs/readme.txt" }.joinToString("\n") + "\n")
        installer.install(plan, target, threads = 1)
        assertArrayEquals(epic.readme, File(target, "Docs/readme.txt").readBytes())
        assertTrue(epic.chunkFetches.get() > before)
    }

    @Test fun repairFetchesOnlyWhatIsWrong() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        installer.install(plan, target, threads = 1)
        val before = epic.chunkFetches.get()
        // everything is right: a repair fetches nothing
        installer.install(plan, target, threads = 1, verify = true)
        assertEquals(before, epic.chunkFetches.get())
        // a file spoiled in place is found by its checksum and fetched again; the others are kept
        File(target, "Docs/readme.txt").writeText("hello from a small FILE")
        installer.install(plan, target, threads = 1, verify = true)
        assertArrayEquals(epic.readme, File(target, "Docs/readme.txt").readBytes())
        assertArrayEquals(epic.exeData, File(target, "Game/Bin/game.exe").readBytes())
        assertTrue(epic.chunkFetches.get() > before)
    }

    @Test fun aRepairChecksEveryFileFirstAndSaysWhatItFound() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        installer.install(plan, target, threads = 1)
        val steps = ArrayList<Pair<Int, Int>>()
        val right = installer.install(plan, target, threads = 1, verify = true, checking = { c, t -> synchronized(steps) { steps += c to t } })
        assertEquals(3, right.checked); assertEquals(0, right.repaired); assertEquals(0L, right.fetchedBytes)
        assertEquals(0 to 3, steps.first()); assertEquals(3 to 3, steps.last())
        File(target, "Docs/readme.txt").writeText("hello from a small FILE")
        val wrong = installer.install(plan, target, threads = 1, verify = true)
        assertEquals(1, wrong.repaired)
        assertEquals(epic.readme.size.toLong(), wrong.fetchedBytes)
    }

    @Test fun aFileTheJournalCallsDoneButIsGoneIsFetchedAgain() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        installer.install(plan, target, threads = 1)
        // the journal still lists it: the quick look before going on finds it missing, and a short one too
        File(target, "Docs/readme.txt").delete()
        File(target, "Game/Bin/game.exe").writeBytes(ByteArray(10))
        installer.install(plan, target, threads = 1)
        assertArrayEquals(epic.readme, File(target, "Docs/readme.txt").readBytes())
        assertArrayEquals(epic.exeData, File(target, "Game/Bin/game.exe").readBytes())
    }

    @Test fun aHalfWrittenFileGoesOnFromWhereItStopped() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        var stop = false
        try {
            installer.install(plan, target, threads = 1, progress = { if (it >= 1000) stop = true }, cancelled = { stop })
            fail("stopped")
        } catch (_: EpicCancelled) { }
        assertEquals("1:1000", File(target, "Game/Bin/game.exe.orion-at").readText())
        val first = epic.firstChunkFetches.get()
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 1, progress = { seen += it })
        // the first piece was not fetched again, and the file is whole and right
        assertEquals(first, epic.firstChunkFetches.get())
        assertArrayEquals(epic.exeData, File(target, "Game/Bin/game.exe").readBytes())
        assertEquals(plan.totalBytes, seen.max())
        assertTrue(target.walkTopDown().none { it.name.endsWith(".orion-part") || it.name.endsWith(".orion-at") })
    }

    @Test fun aHalfWrittenFileThatWasTamperedWithIsWrittenAgainFromTheStart() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        var stop = false
        try {
            installer.install(plan, target, threads = 1, progress = { if (it >= 1000) stop = true }, cancelled = { stop })
            fail("stopped")
        } catch (_: EpicCancelled) { }
        val part = File(target, "Game/Bin/game.exe.orion-part")
        part.writeBytes(part.readBytes().also { it[3] = (it[3] + 1).toByte() })
        val first = epic.firstChunkFetches.get()
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 1, progress = { seen += it })
        assertArrayEquals(epic.exeData, File(target, "Game/Bin/game.exe").readBytes())
        assertTrue(epic.firstChunkFetches.get() > first)
        // what had been counted for the bad start was taken back: the count never runs past the whole
        assertEquals(plan.totalBytes, seen.max())
    }

    @Test fun rejectsACorruptChunk() {
        val epic = FakeEpic().also { it.corrupt = true }
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        val target = folder.newFolder("game")
        try { installer.install(plan, target, threads = 1); fail("installed") } catch (e: IOException) { /* expected */ }
        assertFalse(File(target, "Game/Bin/game.exe").exists())
    }

    @Test fun rejectsAManifestThatIsNotTheOneNamed() {
        val epic = FakeEpic().also { it.manifestHashWrong = true }
        try { EpicInstaller(epic).plan("App", "ns", "cat", "Game", null); fail("planned") } catch (e: IOException) { assertTrue(e.message!!, e.message!!.contains("checksum")) }
    }

    @Test fun stopsWhenCancelled() {
        val epic = FakeEpic()
        val installer = EpicInstaller(epic)
        val plan = installer.plan("App", "ns", "cat", "Game", null)
        try { installer.install(plan, folder.newFolder("g"), cancelled = { true }); fail("installed") } catch (e: EpicCancelled) { /* expected */ }
    }

    @Test fun cleansPaths() {
        assertEquals("a/b.txt", EpicInstaller.cleanPath("a/b.txt"))
        for (bad in listOf("../x", "a/../x", "/abs", "a//b", "C:/x", "a/b:c", "a/./b", "", "a/b ", "a/b\u0001")) assertNull(bad, EpicInstaller.cleanPath(bad))
        assertEquals("Tiny Game", EpicInstaller.folderName("Tiny: Game"))
        assertNull(EpicInstaller.folderName("..."))
    }

    @Test fun findsAntiCheat() {
        assertEquals("Easy Anti-Cheat", EpicInstaller.antiCheat(listOf("Game/EasyAntiCheat/EasyAntiCheat_EOS_Setup.exe")))
        assertEquals("BattlEye", EpicInstaller.antiCheat(listOf("BattlEye/BEService_x64.exe")))
        assertNull(EpicInstaller.antiCheat(listOf("Game/game.exe")))
    }

    @Test fun securesAddresses() {
        assertEquals("https://a.example.com/x/y.manifest?q=1", EpicContent.secure("http://a.example.com:80/x/y.manifest?q=1"))
        assertNull(EpicContent.secure("ftp://a.example.com/x"))
        assertNull(EpicContent.secure("https://u:p@a.example.com/x"))
        assertEquals("https://a.example.com/x", EpicContent.folderOf("https://a.example.com/x/y.manifest?q=1"))
        assertNotNull(EpicContent.parseAsset("""{"elements":[{"buildVersion":"1","manifests":[{"uri":"https://a.example.com/x/y.manifest"}]}]}"""))
        try { EpicContent.parseAsset("""{"elements":[]}"""); fail("parsed") } catch (e: EpicContentException) { /* expected */ }
    }

    @Test
    fun dlcNamesItsGame() {
        val reply = """{"d1":{"id":"d1","title":"Map Pack","mainGameItem":{"id":"g1","title":"Quest"}},"g1":{"id":"g1","title":"Quest","releaseInfo":[{"platform":["Windows"]}]}}"""
        val got = EpicCatalog.parseBulk(reply)
        assertEquals(EpicItem.Kind.DLC, got["d1"]!!.kind)
        assertEquals("g1", got["d1"]!!.mainGame)
        assertEquals(EpicItem.Kind.GAME, got["g1"]!!.kind)
        assertEquals(null, got["g1"]!!.mainGame)
    }
}
