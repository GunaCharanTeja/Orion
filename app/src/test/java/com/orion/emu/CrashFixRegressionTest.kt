package com.orion.emu

import com.orion.emu.core.Sha256Util
import com.orion.emu.gog.GogSession
import com.orion.emu.library.DosPaths
import com.orion.emu.library.GameFiles
import com.orion.emu.library.Scrub
import com.orion.emu.library.StorageVolumes
import com.orion.emu.library.StoreSync
import com.orion.emu.library.SystemSetup
import com.orion.emu.library.VolumeKind
import com.orion.emu.steam.SafeFiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream

class CrashFixRegressionTest {
    @Test
    fun sha256CalculatesAcrossMultiBufferAndPartialReads() {
        val payload = ByteArray(100_000) { ((it * 31) + 7).toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(payload)

        // Simulate a stream returning small uneven chunks across 8 KB boundaries.
        val tricky = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos >= payload.size) -1 else payload[pos++].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= payload.size) return -1
                val step = minOf(len, 113, payload.size - pos)
                System.arraycopy(payload, pos, b, off, step)
                pos += step
                return step
            }
        }

        assertArrayEquals(expected, Sha256Util.calculate(tricky))
        assertArrayEquals(
            MessageDigest.getInstance("SHA-256").digest(ByteArray(0)),
            Sha256Util.calculate(ByteArray(0).inputStream()),
        )
    }

    @Test
    fun gogUnzlibMatchesContentAndRejectsOversizedReply() {
        val raw = "orion-gog-chunk-".repeat(2048).toByteArray()
        val packed = ByteArrayOutputStream().also { out ->
            DeflaterOutputStream(out).use { it.write(raw) }
        }.toByteArray()

        assertArrayEquals(raw, GogSession.unzlib(packed, raw.size + 1024))
        assertEquals("not-zlib", String(GogSession.unzlib("not-zlib".toByteArray(), 64)))

        try {
            GogSession.unzlib(packed, raw.size - 1)
            fail("Expected IOException when uncompressed data exceeds limit")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun storeSyncDueAndVersionIncrementWork() {
        assertTrue(StoreSync.isDue(lastAt = null, now = 10_000L, force = false, intervalMs = 60_000L))
        assertFalse(StoreSync.isDue(lastAt = 5_000L, now = 35_000L, force = false, intervalMs = 60_000L))
        assertTrue(StoreSync.isDue(lastAt = 5_000L, now = 35_000L, force = true, intervalMs = 60_000L))
        assertTrue(StoreSync.isDue(lastAt = 5_000L, now = 65_000L, force = false, intervalMs = 60_000L))
        assertTrue(StoreSync.isDue(lastAt = 50_000L, now = 10_000L, force = false, intervalMs = 60_000L))

        val before = StoreSync.version.value
        StoreSync.notifyChanged()
        assertEquals(before + 1L, StoreSync.version.value)
    }

    @Test
    fun systemSetupClassifyRunSkipsFirstRunBannerWhenAlreadyInstalled() {
        assertEquals(Triple(true, true, false), SystemSetup.classifyRun(alreadyInstalled = false, again = false, missingCount = 3))
        assertEquals(Triple(false, false, true), SystemSetup.classifyRun(alreadyInstalled = true, again = false, missingCount = 0))
        assertEquals(Triple(false, false, false), SystemSetup.classifyRun(alreadyInstalled = true, again = false, missingCount = 1))
        assertEquals(Triple(false, true, false), SystemSetup.classifyRun(alreadyInstalled = true, again = true, missingCount = 0))
    }

    @Test
    fun storageVolumesAndGameFilesSupportSdUsbAndAppExternalFolders() {
        assertEquals(VolumeKind.USB, StorageVolumes.classifyVolume("public:8,1", "Disk"))
        assertEquals(VolumeKind.USB, StorageVolumes.classifyVolume(null, "SanDisk USB drive"))
        assertEquals(VolumeKind.SD_CARD, StorageVolumes.classifyVolume("public:179,64", "SD card"))
        // OTG USB drives whose StorageVolume description omits "usb"/"otg" still classify as USB when USB MSC is attached
        assertEquals(VolumeKind.USB, StorageVolumes.classifyVolume(null, "New Volume", mountKind = null, hasUsbMassStorage = true))
        assertEquals(VolumeKind.SD_CARD, StorageVolumes.classifyVolume(null, "SD card", mountKind = null, hasUsbMassStorage = true))
        // Concise tab labels never wrap or end with a trailing colon
        assertEquals("SD card", StorageVolumes.removableLabel(VolumeKind.SD_CARD, "MyCard"))
        assertEquals("USB drive", StorageVolumes.removableLabel(VolumeKind.USB, "MyUsb\nDrive"))
        assertEquals("MyUsb Drive", StorageVolumes.cleanDescription(VolumeKind.USB, "MyUsb\nDrive"))

        val baseDrives = DosPaths.parse("F:/storage/emulated/0D:/storage/emulated/0/Download")
        val usbDrives = DosPaths.reaching("/mnt/media_rw/99AA-BB11/Games/MyGame/game.exe", baseDrives)
        assertEquals(DosPaths.Drive('E', "/mnt/media_rw/99AA-BB11"), usbDrives.last())

        val tempRoot = Files.createTempDirectory("orion-storage-test").toFile()
        try {
            val usbRoot = File(tempRoot, "99AA-BB11").apply { mkdirs() }
            val appExtRoot = File(usbRoot, "Android/data/com.orion.emu/files").apply { mkdirs() }
            val gameDir = File(appExtRoot, "OrionGames/Steam/MyGame").apply { mkdirs() }
            val protectedStoreDir = File(usbRoot, "OrionGames/Steam").apply { mkdirs() }
            val androidManaged = File(usbRoot, "Android/obb/other").apply { mkdirs() }

            val roots = listOf(usbRoot, appExtRoot)
            assertEquals(null, GameFiles.refusal(gameDir, roots, emptyList(), emptyList()))
            assertTrue(GameFiles.refusal(protectedStoreDir, roots, emptyList(), emptyList()) != null)
            assertTrue(GameFiles.refusal(androidManaged, roots, emptyList(), emptyList()) != null)

            // SafeFiles.delete removes read-only FAT32/exFAT-style files cleanly.
            val ro = File(gameDir, "readonly.dat").apply { writeText("ok"); setReadOnly() }
            SafeFiles.delete(gameDir)
            assertFalse(ro.exists())
            assertFalse(gameDir.exists())
        } finally {
            SafeFiles.delete(tempRoot)
        }

        val cleaned = Scrub.clean("USB at /storage/DISK-LABEL/Games and /mnt/media_rw/99AA-BB11/Game")
        assertFalse("DISK-LABEL" in cleaned)
        assertFalse("99AA-BB11" in cleaned)
    }
}
