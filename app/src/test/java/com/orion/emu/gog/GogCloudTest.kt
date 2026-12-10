package com.orion.emu.gog

import com.orion.emu.library.SaveState
import java.io.File
import java.util.zip.GZIPInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GogCloudTest {
    @get:Rule val tmp = TemporaryFolder()

    private val config = """{"content":{"Windows":{"cloudStorage":{"enabled":true,"locations":[
        {"name":"__default","location":"<?SAVED_GAMES?>/Some Game"},{"name":"saves","location":"<?INSTALL?>\\saves"}]}}}}"""

    @Test fun configNamesThePlaces() {
        val c = GogCloud.parseConfig(config, "12345678")
        assertTrue(c.enabled)
        assertEquals(listOf("__default", "saves"), c.locations.map { it.name })
    }

    @Test fun configWithNoPlacesMeansTheSdkFolderAndNoFolderName() {
        val c = GogCloud.parseConfig("""{"content":{"Windows":{"cloudStorage":{"enabled":true}}}}""", "99999999")
        assertEquals(listOf(""), c.locations.map { it.name })
        assertTrue(c.locations[0].template.contains("Applications/99999999/Storage/Shared/Files"))
    }

    @Test fun disabledOrMissingConfigIsNotEnabled() {
        assertFalse(GogCloud.parseConfig("""{"content":{"Windows":{"cloudStorage":{"enabled":false}}}}""", "1").enabled)
        assertFalse(GogCloud.parseConfig("{}", "1").enabled)
        assertFalse(GogCloud.parseConfig("not json", "1").enabled)
    }

    @Test fun placesLieUnderTheUserOrTheInstall() {
        val user = tmp.newFolder("user")
        val install = tmp.newFolder("game")
        assertEquals(File(user, "Saved Games/Some Game"), GogCloud.place("<?SAVED_GAMES?>/Some Game", install, user))
        assertEquals(File(user, "AppData/Local/X/y"), GogCloud.place("<?APPLICATION_DATA_LOCAL?>\\X\\y", install, user))
        assertEquals(File(user, "AppData/LocalLow/Z"), GogCloud.place("<?APPLICATION_DATA_LOCAL_LOW?>/Z", install, user))
        assertEquals(File(install, "saves"), GogCloud.place("<?INSTALL?>\\saves", install, user))
        assertEquals(File(user, "AppData/Local/Q"), GogCloud.place("%LOCALAPPDATA%/Q", install, user))
    }

    @Test fun aTemplateThatLeavesItsFolderOrIsUnknownGivesNothing() {
        val user = tmp.newFolder("u2")
        assertNull(GogCloud.place("<?DOCUMENTS?>/../../etc", null, user))
        assertNull(GogCloud.place("<?NOPE?>/x", null, user))
        assertNull(GogCloud.place("C:/Windows", null, user))
        assertNull(GogCloud.place("<?INSTALL?>/x", null, user))
    }

    @Test fun listingKeepsAPlacesObjectsAndDropsDeletedOnes() {
        val reply = """[
            {"name":"__default/slot 1.sav","hash":"AAAA","bytes":10,"last_modified":"2026-04-02T20:34:00.123456+00:00"},
            {"name":"__default/gone.sav","hash":"${GogCloud.DELETED}","bytes":0,"last_modified":"2026-04-02T20:34:00+00:00"},
            {"name":"saves/a.sav","hash":"bbbb","bytes":5,"last_modified":"x"}]"""
        val a = GogCloud.parseListing(reply, "__default")
        assertEquals(listOf("__default/slot 1.sav"), a.map { it.name })
        assertEquals("aaaa", a[0].hash)
        assertEquals(1775162040L, a[0].time)
        assertEquals(2, GogCloud.parseListing(reply, "").size)
        assertEquals(0L, GogCloud.time("garbage"))
    }

    @Test fun objectAddressesEncodeEachPartOnItsOwn() {
        assertEquals("https://cloudstorage.gog.com/v1/7/8/__default/my%20save%20%281%29/a%2Bb.sav", GogCloud.objectUrl("7", "8", "__default/my save (1)/a+b.sav"))
    }

    @Test fun packingIsTheSameEveryTimeAndUnpacksToTheFile() {
        val f = tmp.newFile("a.sav").apply { writeBytes(ByteArray(5000) { (it % 7).toByte() }) }
        val one = GogCloud.gzippedMd5(f)
        Thread.sleep(1100)
        f.setLastModified(System.currentTimeMillis())
        assertEquals(one, GogCloud.gzippedMd5(f))
        val out = tmp.newFile("a.gz")
        assertEquals(one, GogCloud.pack(f, out))
        assertTrue(GZIPInputStream(out.inputStream()).use { it.readBytes() }.contentEquals(f.readBytes()))
        assertEquals(GogCloud.md5(f.readBytes()), GogCloud.md5(f))
    }

    @Test fun credentialsComeFromTheBuildAndMustBePlain() {
        fun manifest(id: String, secret: String) = GogContent.BuildManifest("1", "2", "dir", emptyList(), emptyList(), emptyMap(), id, secret)
        assertNotNull(GogCloud.credentials(manifest("12345678901", "abcdef0123456789")))
        assertNull(GogCloud.credentials(manifest("", "abcdef0123456789")))
        assertNull(GogCloud.credentials(manifest("12345678901", "ab/../cd")))
    }

    @Test fun stateFollowsWhatEachSideHeldWhenTheyLastAgreed() {
        val base = "p1" to "c1"
        assertEquals(SaveState.SAME, GogCloud.state("p1", "c1", base, null))
        assertEquals(SaveState.NEWER_PHONE, GogCloud.state("p2", "c1", base, null))
        assertEquals(SaveState.NEWER_CLOUD, GogCloud.state("p1", "c2", base, null))
        assertEquals(SaveState.BOTH, GogCloud.state("p2", "c2", base, null))
        assertEquals(SaveState.BOTH, GogCloud.state("p2", "c2", null, null))
        assertEquals(SaveState.SAME, GogCloud.state("p2", "c2", null, true))
        assertEquals(SaveState.ONLY_PHONE, GogCloud.state("p1", null, null, null))
        assertEquals(SaveState.GONE_FROM_CLOUD, GogCloud.state("p1", null, base, null))
        assertEquals(SaveState.ONLY_CLOUD, GogCloud.state(null, "c1", null, null))
        assertEquals(SaveState.GONE_FROM_PHONE, GogCloud.state(null, "c1", base, null))
    }
}
