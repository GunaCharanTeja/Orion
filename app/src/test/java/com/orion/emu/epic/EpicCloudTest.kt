package com.orion.emu.epic

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicCloudTest {
    private val user = File("build/tmp/epic-user")

    private fun sha1(b: ByteArray) = MessageDigest.getInstance("SHA-1").digest(b)

    /** Reads a file of the snapshot as a client would: its parts out of the decoded chunks. */
    private fun read(manifest: EpicManifest, chunkFiles: Map<String, ByteArray>, name: String): ByteArray {
        val file = manifest.files.first { it.name == name }
        val out = java.io.ByteArrayOutputStream()
        for (part in file.parts) {
            val chunk = manifest.chunks[part.chunk]
            val raw = chunkFiles.getValue(EpicCloud.chunkName(EpicSaveChunk(chunk.guid, chunk.rollingHash, chunk.sha1, chunk.group, chunk.window.toInt(), chunk.fileSize.toInt())))
            val data = EpicContent.decodeChunk(raw, chunk.window)
            assertArrayEquals(chunk.sha1, sha1(data))
            out.write(data, part.offset.toInt(), part.size.toInt())
        }
        return out.toByteArray()
    }

    @Test fun aSnapshotIsReadBackByTheManifestReaderAndTheChunkDecoder() {
        val a = ByteArray(300) { it.toByte() }
        val b = ByteArray(1_500_000) { (it * 7).toByte() }
        val c = "héllo".toByteArray()
        val snap = EpicCloud.snapshot("App1", "acc123", "{AppData}/Game/Saves", null, emptySet(), listOf("slot2.sav" to b, "slot1.sav" to a, "Üml/ü.dat" to c), Instant.parse("2026-04-02T20:34:00Z"))
        assertEquals("manifests/2026.04.02-20.34.00.manifest", snap.manifestName)
        val m = EpicManifest.parse(snap.manifest)
        assertEquals(listOf("slot1.sav", "slot2.sav", "Üml/ü.dat").sortedBy { it.lowercase() }, m.files.map { it.name })
        assertEquals("2026.04.02-20.34.00", m.buildVersion)
        assertArrayEquals(a, read(m, snap.chunks, "slot1.sav"))
        assertArrayEquals(b, read(m, snap.chunks, "slot2.sav"))
        assertArrayEquals(c, read(m, snap.chunks, "Üml/ü.dat"))
        assertArrayEquals(sha1(b), m.files.first { it.name == "slot2.sav" }.sha1)
        // the 1.5 MB file spans two chunks, and the small files share one with its tail
        assertEquals(2, m.chunks.size)
    }

    @Test fun keptFilesKeepTheirChunksAndNewFilesAddTheirOwn() {
        val first = EpicCloud.snapshot("App1", "acc123", "{AppData}/G", null, emptySet(), listOf("a.sav" to ByteArray(10) { 1 }, "b.sav" to ByteArray(20) { 2 }))
        val old = EpicManifest.parse(first.manifest)
        val next = EpicCloud.snapshot("App1", "acc123", "{AppData}/G", old, setOf("a.sav"), listOf("b.sav" to ByteArray(25) { 3 }, "c.sav" to ByteArray(5) { 4 }))
        val m = EpicManifest.parse(next.manifest)
        assertEquals(listOf("a.sav", "b.sav", "c.sav"), m.files.map { it.name })
        val all = first.chunks + next.chunks
        assertArrayEquals(ByteArray(10) { 1 }, read(m, all, "a.sav"))
        assertArrayEquals(ByteArray(25) { 3 }, read(m, all, "b.sav"))
        // a.sav still points to the first snapshot's chunk, which is not sent again
        assertTrue(next.chunks.keys.none { it in first.chunks })
    }

    @Test fun anEmptyFileIsLeftOut() {
        val s = EpicCloud.snapshot("App1", "acc123", "{AppData}/G", null, emptySet(), listOf("e.sav" to ByteArray(0), "f.sav" to ByteArray(3)))
        assertEquals(listOf("f.sav"), EpicManifest.parse(s.manifest).files.map { it.name })
    }

    @Test fun rollingHashOfNothingIsZeroAndDependsOnOrder() {
        assertEquals(0L, EpicCloud.rollingHash(ByteArray(0)))
        assertTrue(EpicCloud.rollingHash(byteArrayOf(1, 2)) != EpicCloud.rollingHash(byteArrayOf(2, 1)))
        // values from an independent computation of the same hash (CRC-64 table with Epic's polynomial, folded with a rotate)
        assertEquals(0L, EpicCloud.rollingHash(byteArrayOf(0)))
        assertEquals(-5535402513002963089L, EpicCloud.rollingHash(byteArrayOf(1)))
        assertEquals(-5245678953601321521L, EpicCloud.rollingHash(byteArrayOf(1, 2, 3, 4, 5)))
    }

    @Test fun listingsAndLinks() {
        val reply = """{"files":{"acc/App1/manifests/2026.01.01-00.00.00.manifest":{"lastModified":"2026-01-01T00:00:00.000Z","readLink":"https://s3.example/m1"},
            "acc/App1/manifests/2026.02.01-00.00.00.manifest":{"lastModified":"2026-02-01T00:00:00.000Z","readLink":"https://s3.example/m2"},
            "acc/App1/x.sav":{"lastModified":"2026-03-01T00:00:00.000Z","readLink":"http://insecure/x"}}}"""
        val list = EpicCloud.parseListing(reply, "App1")
        assertEquals(2, list.size)
        assertEquals("manifests/2026.02.01-00.00.00.manifest", EpicCloud.latestManifest(list)?.path)
        val links = EpicCloud.parseLinks("""{"files":{"acc/App1/ChunksV4/00/AA_BB.chunk":{"writeLink":"https://s3.example/w"},"x":{"writeLink":"file:///etc"}}}""", "App1", "writeLink")
        assertEquals(mapOf("ChunksV4/00/AA_BB.chunk" to "https://s3.example/w"), links)
        assertEquals("""{"files":["a","b"]}""", EpicCloud.linksBody(listOf("a", "b")))
        assertNull(EpicCloud.latestManifest(emptyList()))
    }

    @Test fun addressesCheckTheirParts() {
        assertEquals("https://${EpicCloud.HOST}/api/v1/access/egstore/savesync/acc1/Game_1/manifests/", EpicCloud.listUrl("acc1", "Game_1", true))
        assertNull(EpicCloud.base("../x", "Game"))
        assertNull(EpicCloud.base("acc", "a/b"))
        assertFalse(EpicCloud.safeLink("https://user:pw@host/x"))
        assertFalse(EpicCloud.safeLink("ftp://host/x"))
    }

    @Test fun theCatalogSetupNeedsAFolder() {
        val entry = JSONObject("""{"customAttributes":{"CloudSaveFolder":{"value":"{AppData}/../LocalLow/Foo"},"CloudIncludeList":{"value":"*.sav; Profile/*"},"CloudExcludeList":{"value":"*.tmp"}}}""")
        val setup = EpicCloud.parseSetup(entry)!!
        assertEquals("{AppData}/../LocalLow/Foo", setup.folder)
        assertEquals(listOf("*.sav", "Profile/*"), setup.include)
        assertTrue(EpicCloud.wanted("slot1.sav", setup))
        assertTrue(EpicCloud.wanted("deep/slot1.sav", setup))
        assertTrue(EpicCloud.wanted("Profile/a.dat", setup))
        assertFalse(EpicCloud.wanted("other.dat", setup))
        assertFalse(EpicCloud.wanted("x.tmp", EpicSaveSetup("f", emptyList(), listOf("*.tmp"))))
        assertNull(EpicCloud.parseSetup(JSONObject("""{"customAttributes":{}}""")))
        assertNull(EpicCloud.parseSetup(JSONObject("""{"title":"x"}""")))
    }

    @Test fun placesLieInsideTheUsersFolderOrTheInstall() {
        val install = File("build/tmp/epic-install")
        fun at(t: String) = EpicCloud.place(t, install, user, "acc123", "App1")?.path?.replace('\\', '/')
        assertEquals("build/tmp/epic-user/AppData/Local/Foo/Saved", at("{AppData}/Foo/Saved"))
        assertEquals("build/tmp/epic-user/AppData/LocalLow/Foo", at("{AppData}/../LocalLow/Foo"))
        assertEquals("build/tmp/epic-user/Documents/My Games/acc123", at("{UserDir}\\My Games\\{EpicID}"))
        assertEquals("build/tmp/epic-user/Saved Games/App1", at("{UserSavedGames}/{AppName}"))
        assertEquals("build/tmp/epic-install/Saves", at("{InstallDir}/Saves"))
        assertNull(at("{AppData}/../../../Windows"))
        assertNull(at("{InstallDir}/../x"))
        assertNull(at("C:/Windows"))
        assertNull(at("{Unknown}/x"))
        assertNull(at("{AppData}/{Surprise}/x"))
        assertNull(EpicCloud.place("{InstallDir}/x", null, user, "acc123", "App1"))
        assertNull(EpicCloud.place("{AppData}/x", install, user, "../x", "App1"))
    }

    @Test fun chunkNamesFollowTheCdnLayout() {
        val s = EpicCloud.snapshot("App1", "acc123", "{AppData}/G", null, emptySet(), listOf("a.sav" to ByteArray(4) { 9 }), random = SecureRandom())
        val m = EpicManifest.parse(s.manifest)
        assertEquals(1, s.chunks.size)
        assertEquals(m.chunkPath(m.chunks[0]), s.chunks.keys.single())
        assertNotNull(s.chunks.keys.single().let { Regex("^ChunksV4/\\d\\d/[0-9A-F]{16}_[0-9A-F]{32}\\.chunk$").find(it) })
    }
}
