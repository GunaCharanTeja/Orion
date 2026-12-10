package com.orion.emu.gog

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A GOG in memory with one small game, so that the whole install can be run without a network or an account. */
private class FakeGog : GogSource {
    private fun md5(b: ByteArray) = GogInstaller.hex(MessageDigest.getInstance("MD5").digest(b))
    private fun zlib(b: ByteArray) = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(b) } }.toByteArray()

    val chunkFetches = AtomicInteger()
    var corrupt = false
    private val store = HashMap<String, ByteArray>() // packed md5 -> packed bytes

    class Made(val json: String, val unpacked: ByteArray)

    private fun chunkJson(data: ByteArray): String {
        val packed = zlib(data)
        store[md5(packed)] = packed
        return """{"md5":"${md5(data)}","compressedMd5":"${md5(packed)}","size":${data.size},"compressedSize":${packed.size}}"""
    }

    val exe = ByteArray(250_000) { (it * 7 % 251).toByte() }
    val readme = "hello from a small file".toByteArray()
    val info = """{"gameId":"100","playTasks":[{"isPrimary":true,"category":"game","path":"game.exe","arguments":"-x"}]}""".toByteArray()
    val dataBlob = ByteArray(300) { (it % 13).toByte() }

    private val depotJson: String by lazy {
        val half = exe.size / 2
        val c1 = chunkJson(exe.copyOfRange(0, half))
        val c2 = chunkJson(exe.copyOfRange(half, exe.size))
        val container = chunkJson(readme + info + dataBlob)
        """{"depot":{"smallFilesContainer":{"chunks":[$container]},"items":[
            {"type":"DepotDirectory","path":"data"},
            {"type":"DepotFile","path":"game.exe","md5":"${md5(exe)}","chunks":[$c1,$c2]},
            {"type":"DepotFile","path":"data\\readme.txt","md5":"${md5(readme)}","sfcRef":{"offset":0,"size":${readme.size}}},
            {"type":"DepotFile","path":"goggame-100.info","sfcRef":{"offset":${readme.size},"size":${info.size}}}]}}"""
    }

    private val depotHash = "1111111111111111111111111111111d"
    private val buildHash = "2222222222222222222222222222222b"

    override fun json(url: String, signedIn: Boolean, limit: Int): String = when {
        url.contains("/builds?") -> """{"items":[{"build_id":"77","generation":2,"version_name":"1.0","link":"https://cdn.gog.com/content-system/v2/meta/22/22/$buildHash"}]}"""
        url.endsWith(buildHash) -> """{"version":2,"baseProductId":"100","buildId":"77","installDirectory":"Tiny: Game","depots":[
            {"manifest":"$depotHash","productId":"100","languages":["*"],"osBitness":["64"]}]}"""
        url.endsWith(depotHash) -> depotJson
        url.contains("/secure_link") -> """{"urls":[{"url_format":"https://cdn.example/{path}?t={t}","priority":1,"parameters":{"path":"/base","t":"x","expires_at":${(System.currentTimeMillis() / 1000) + 3600}}}]}"""
        else -> throw IOException("unexpected $url")
    }

    override fun chunk(url: String, limit: Int): ByteArray {
        chunkFetches.incrementAndGet()
        val locator = url.substringAfterLast('/').substringBefore('?')
        val bytes = store[locator] ?: throw GogHttpException(404)
        return if (corrupt) bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else bytes
    }
}

class GogInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun planThenInstallWritesEveryFileRight() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny Game", listOf("en"))
        assertEquals("Tiny Game", plan.folder)
        assertEquals(3, plan.files.size)
        assertEquals("77", plan.buildId)
        val target = folder.newFolder("game")
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 3, progress = { synchronized(seen) { seen += it } })
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
        assertArrayEquals(gog.readme, File(target, "data/readme.txt").readBytes())
        assertArrayEquals(gog.info, File(target, "goggame-100.info").readBytes())
        assertEquals(plan.totalBytes, seen.max())
        assertFalse(target.walkTopDown().any { it.name.endsWith(".orion-part") })
        val task = GogContent.playTask(File(target, "goggame-100.info").readText())!!
        assertEquals("game.exe", task.path)
    }

    @Test fun aSecondRunFetchesNothingBecauseTheJournalKnowsTheFiles() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        installer.install(plan, target)
        val after = gog.chunkFetches.get()
        assertTrue(after > 0)
        installer.install(plan, target)
        assertEquals(after, gog.chunkFetches.get())
    }

    @Test fun aJournalOfAnotherBuildIsNotTrusted() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        installer.install(plan, target)
        val after = gog.chunkFetches.get()
        // spoiled in place, the same length: only a journal that is believed would let it stay
        File(target, "game.exe").writeBytes(gog.exe.copyOf().also { it[9] = (it[9] + 1).toByte() })
        File(target, GogInstaller.JOURNAL).writeText("build:1\ngame.exe\ngoggame-100.info\ndata/readme.txt\n")
        installer.install(plan, target)
        assertTrue(gog.chunkFetches.get() > after)
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
    }

    @Test fun aRepairChecksEveryFileFirstAndSaysWhatItFound() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        installer.install(plan, target)
        val steps = ArrayList<Pair<Int, Int>>()
        val right = installer.install(plan, target, verify = true, checking = { c, t -> synchronized(steps) { steps += c to t } })
        assertEquals(3, right.checked); assertEquals(0, right.repaired); assertEquals(0L, right.fetchedBytes)
        assertEquals(0 to 3, steps.first()); assertEquals(3 to 3, steps.last())
        File(target, "game.exe").writeBytes(gog.exe.copyOf().also { it[5] = (it[5] + 1).toByte() })
        val wrong = installer.install(plan, target, verify = true)
        assertEquals(1, wrong.repaired)
        assertEquals(gog.exe.size.toLong(), wrong.fetchedBytes)
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
    }

    @Test fun aFileTheJournalCallsDoneButIsGoneIsFetchedAgain() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        installer.install(plan, target)
        File(target, "data/readme.txt").delete()
        File(target, "game.exe").writeBytes(ByteArray(10))
        installer.install(plan, target)
        assertArrayEquals(gog.readme, File(target, "data/readme.txt").readBytes())
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
    }

    @Test fun aHalfWrittenFileGoesOnFromWhereItStopped() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        var stop = false
        try {
            installer.install(plan, target, threads = 1, progress = { if (it >= gog.exe.size / 2) stop = true }, cancelled = { stop })
            fail("stopped")
        } catch (_: GogCancelled) { }
        assertEquals("1:${gog.exe.size / 2}", File(target, "game.exe.orion-at").readText())
        val first = gog.chunkFetches.get()
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 1, progress = { seen += it })
        // the second half of the game file and the small files' container: the first half is not fetched again
        assertEquals(first + 2, gog.chunkFetches.get())
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
        assertEquals(plan.totalBytes, seen.max())
        assertTrue(target.walkTopDown().none { it.name.endsWith(".orion-part") || it.name.endsWith(".orion-at") })
    }

    @Test fun aHalfWrittenFileThatWasTamperedWithIsWrittenAgainFromTheStart() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        var stop = false
        try {
            installer.install(plan, target, threads = 1, progress = { if (it >= gog.exe.size / 2) stop = true }, cancelled = { stop })
            fail("stopped")
        } catch (_: GogCancelled) { }
        val part = File(target, "game.exe.orion-part")
        part.writeBytes(part.readBytes().also { it[7] = (it[7] + 1).toByte() })
        val seen = ArrayList<Long>()
        installer.install(plan, target, threads = 1, progress = { seen += it })
        assertArrayEquals(gog.exe, File(target, "game.exe").readBytes())
        assertEquals(plan.totalBytes, seen.max())
    }

    @Test fun aCorruptedPieceIsNeverWritten() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        gog.corrupt = true
        val target = folder.newFolder("game")
        try { installer.install(plan, target); fail("a corrupt piece must fail the install") } catch (e: IOException) { assertTrue(e.message!!.contains("checksum")) }
        assertFalse(File(target, "game.exe").exists())
    }

    @Test fun cancellingStopsTheInstall() {
        val gog = FakeGog()
        val installer = GogInstaller(gog)
        val plan = installer.plan("100", "Tiny", listOf("en"))
        val target = folder.newFolder("game")
        try { installer.install(plan, target, cancelled = { true }); fail() } catch (_: GogCancelled) {}
        assertFalse(File(target, "game.exe").exists())
    }

    @Test fun inflateDemandsTheExactSize() {
        val data = ByteArray(1000) { it.toByte() }
        val packed = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { it.write(data) } }.toByteArray()
        assertArrayEquals(data, GogInstaller.inflate(packed, 1000))
        try { GogInstaller.inflate(packed, 999); fail() } catch (_: IOException) {}
        try { GogInstaller.inflate(packed, 1001); fail() } catch (_: IOException) {}
    }

    @Test fun folderNamesAreSafeOnBothSystems() {
        assertEquals("Tiny Game", GogInstaller.folderName("Tiny: Game"))
        assertEquals("a b", GogInstaller.folderName("a/b"))
        assertEquals(null, GogInstaller.folderName("..."))
        assertEquals(null, GogInstaller.folderName("   "))
    }
}
