package com.orion.emu.library

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupTest {
    private fun manifest(created: Long = 5L, format: Int = 1) =
        JSONObject().put("format", format).put("created", created).put("app", "1.0").put("containers", JSONArray().put(1)).put("games", JSONArray().put("a").put("b")).toString().toByteArray()

    private fun zip(vararg items: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> items.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return out.toByteArray()
    }

    @Test fun roundTrips() {
        val out = ByteArrayOutputStream()
        Backup.write(out, mapOf("manifest.json" to manifest(), "library/a/info.json" to "{}".toByteArray(), "containers/1/config.json" to "{\"name\":\"x\"}".toByteArray()))
        val back = Backup.read(ByteArrayInputStream(out.toByteArray()))
        assertEquals(3, back.size)
        assertEquals("{}", String(back.getValue("library/a/info.json")))
        val s = Backup.summary(back)!!
        assertEquals(5L, s.created)
        assertEquals(1, s.containers)
        assertEquals(2, s.games)
    }

    @Test fun refusesWhatIsNotABackup() {
        try { Backup.read(ByteArrayInputStream(zip("x.txt" to ByteArray(3)))); fail("read") } catch (e: IOException) { /* expected */ }
        try { Backup.read(ByteArrayInputStream(ByteArray(0))); fail("read") } catch (e: IOException) { /* expected */ }
    }

    @Test fun refusesUnsafeNames() {
        for (bad in listOf("../evil", "a/../../evil", "/abs", "a//b", "a\\b", "a/./b", "")) {
            assertFalse(bad, Backup.safeName(bad))
        }
        assertTrue(Backup.safeName("containers/1/desktop/Game (1).desktop"))
        try { Backup.read(ByteArrayInputStream(zip("manifest.json" to manifest(), "../evil" to ByteArray(1)))); fail("read") } catch (e: IOException) { /* expected */ }
        try { Backup.write(ByteArrayOutputStream(), mapOf("../evil" to ByteArray(1))); fail("written") } catch (e: IllegalArgumentException) { /* expected */ }
    }

    @Test fun aNewerFormatIsNotRead() {
        assertNull(Backup.summary(mapOf("manifest.json" to manifest(format = 2))))
        assertNotNull(Backup.summary(mapOf("manifest.json" to manifest(format = 1))))
        assertNull(Backup.summary(mapOf("manifest.json" to "nonsense".toByteArray())))
    }

    @Test fun settingsKeepTheirTypesAndDropSecrets() {
        val all = mapOf<String, Any>(
            "dark_mode" to true, "count" to 3, "stamp" to 1796857645411L, "ratio" to 1.5f, "components_source" to "orion",
            "orion_path_uri" to "content://x", "inputcontrols_app_version" to 21, "steam_token" to "secret", "Password_hint" to "x", "cookieJar" to "x",
        )
        val json = Backup.prefsToJson(all)
        assertEquals(5, json.length())
        val back = Backup.prefsFromJson(JSONObject(json.toString()))
        assertEquals(true, back.getValue("dark_mode").value)
        assertEquals(3, back.getValue("count").value)
        assertEquals(1796857645411L, back.getValue("stamp").value)
        assertEquals(1.5f, back.getValue("ratio").value)
        assertEquals("orion", back.getValue("components_source").value)
        assertEquals('l', back.getValue("stamp").type)
        assertNull(back["steam_token"])
        assertNull(back["orion_path_uri"])
    }

    @Test fun settingsFromAFileAreNotTrusted() {
        // a hand-made backup naming a secret key or a bad type puts nothing in
        val json = JSONObject().put("my_token", JSONArray().put("s").put("x")).put("odd", JSONArray().put("z").put(1)).put("plain", "not an array")
        assertTrue(Backup.prefsFromJson(json).isEmpty())
    }

    @Test fun aRestoredContainerKeepsItsSettingsButNotComponentVersions() {
        val saved = JSONObject("""{"id":4,"name":"Mine","screenSize":"1920x1080","envVars":"A=1","emulator":"box64","wineVersion":"Proton-9","box64Version":"0.3.0","fexcoreVersion":"2501","dxwrapper":"dxvk-2.4","dxwrapperConfig":"version=2.4","extraData":{"imgVersion":"22"},"drives":"D:/x"}""")
        val overlay = Backup.containerOverlay(saved)
        assertEquals("1920x1080", overlay.getString("screenSize"))
        assertEquals("A=1", overlay.getString("envVars"))
        assertEquals("box64", overlay.getString("emulator"))
        assertEquals("D:/x", overlay.getString("drives"))
        for (k in listOf("id", "name", "wineVersion", "box64Version", "fexcoreVersion", "dxwrapper", "dxwrapperConfig", "extraData")) assertFalse(k, overlay.has(k))
    }
}
