package com.orion.emu.library

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class BaseTest {
    private lateinit var folder: File

    @Before fun start() { folder = Files.createTempDirectory("packs").toFile() }
    @After fun stop() { folder.deleteRecursively() }

    private fun asset() = Asset(listOf("https://dl.example/x"), 10, "a".repeat(64))
    private fun pack(id: String, version: Int = 1, optional: Boolean = false) = Pack(id, version, asset(), optional, 0)
    private fun manifest(vararg packs: Pack) = Manifest(1, "dev", 0, 0, null, 22, packs.toList(), emptyList())

    private val installOnly = setOf("imagefs.tzst", "proton.tzst")

    @Test fun anInstalledSystemDoesNotNeedTheLinuxFilesAgain() {
        val all = manifest(pack("imagefs.tzst"), pack("proton.tzst"), pack("layers.tzst"))
        assertEquals(listOf("layers.tzst"), Base.required(all, installed = true, installOnly, emptySet()).map { it.id })
        assertEquals(listOf("imagefs.tzst", "proton.tzst", "layers.tzst"), Base.required(all, installed = false, installOnly, emptySet()).map { it.id })
    }

    @Test fun optionalPacksAreLeftForWhenTheyAreAsked() {
        val all = manifest(pack("layers.tzst"), pack("dxwrapper/dxvk-1.10.3.tzst", optional = true))
        assertEquals(listOf("layers.tzst"), Base.required(all, true, installOnly, emptySet()).map { it.id })
    }

    @Test fun onlyTheDriversThatFitThePhoneAreNeeded() {
        val all = manifest(
            pack("graphics_driver/adrenotools-turnip27.0.0.tzst"),
            pack("graphics_driver/adrenotools-turnip27.0.0-a8xx.tzst"),
            pack("graphics_driver/adrenotools-turnip27.0.0-all.tzst"),
        )
        val fit = setOf("graphics_driver/adrenotools-turnip27.0.0.tzst", "graphics_driver/adrenotools-turnip27.0.0-all.tzst")
        assertEquals(fit.toList(), Base.required(all, true, installOnly, fit).map { it.id })
        assertEquals(emptyList<String>(), Base.required(all, true, installOnly, emptySet()).map { it.id })
    }

    @Test fun aPackIsMissingUntilItIsDownloadedAndIndexed() {
        val index = PackIndex(File(folder, "index.json"))
        val layers = pack("layers.tzst", version = 2)
        assertEquals(listOf(layers), Base.missing(listOf(layers), index, folder) { false })

        // a file that is there but was never checked is not trusted
        File(folder, "layers.tzst").writeText("x")
        assertEquals(listOf(layers), Base.missing(listOf(layers), index, folder) { false })

        index.put("layers.tzst", 2)
        assertEquals(emptyList<Pack>(), Base.missing(listOf(layers), index, folder) { false })
    }

    @Test fun anOlderPackIsMissingWhenTheManifestHasANewerOne() {
        val index = PackIndex(File(folder, "index.json"))
        File(folder, "layers.tzst").writeText("x")
        index.put("layers.tzst", 1)
        val newer = pack("layers.tzst", version = 2)
        assertEquals(listOf(newer), Base.missing(listOf(newer), index, folder) { false })
    }

    @Test fun aPackThatIsIndexedButGoneFromTheDiskIsMissing() {
        val index = PackIndex(File(folder, "index.json"))
        index.put("layers.tzst", 1)
        val layers = pack("layers.tzst")
        assertEquals(listOf(layers), Base.missing(listOf(layers), index, folder) { false })
    }

    @Test fun aPackTheAppBringsIsNeverMissing() {
        val index = PackIndex(File(folder, "index.json"))
        val layers = pack("layers.tzst")
        assertEquals(emptyList<Pack>(), Base.missing(listOf(layers), index, folder) { it == "layers.tzst" })
    }

    @Test fun theIndexSurvivesARestart() {
        val file = File(folder, "index.json")
        PackIndex(file).apply { put("a.tzst", 3); put("b/c.tzst", 7); remove("a.tzst") }
        val again = PackIndex(file)
        assertNull(again.version("a.tzst"))
        assertEquals(7, again.version("b/c.tzst"))
    }

    @Test fun aBrokenIndexIsAnEmptyOne() {
        val file = File(folder, "index.json")
        file.writeText("{not json")
        assertNull(PackIndex(file).version("a.tzst"))
    }

    @Test fun aFileIsIntactOnlyWhenItsSizeAndHashBothMatch() {
        val file = File(folder, "x.tzst").apply { writeText("hello") }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest("hello".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(true, Base.intact(file, Asset(listOf("https://a.example/x"), 5, hash)))
        assertEquals(false, Base.intact(file, Asset(listOf("https://a.example/x"), 6, hash)))
        assertEquals(false, Base.intact(file, Asset(listOf("https://a.example/x"), 5, "0".repeat(64))))
        file.writeText("hellx")
        assertEquals(false, Base.intact(file, Asset(listOf("https://a.example/x"), 5, hash)))
        assertEquals(false, Base.intact(File(folder, "gone"), Asset(listOf("https://a.example/x"), 5, hash)))
    }
}
