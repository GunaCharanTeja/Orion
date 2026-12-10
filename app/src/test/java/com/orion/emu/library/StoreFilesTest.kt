package com.orion.emu.library

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreFilesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun half(size: Int, bytes: ByteArray): File = temp.newFile("a.bin.orion-part").also { f ->
        java.io.RandomAccessFile(f, "rw").use { it.setLength(size.toLong()); it.write(bytes) }
    }

    @Test fun aNoteIsBelievedOnlyForAFileOfTheRightSize() {
        val part = half(100, ByteArray(40) { 1 })
        val mark = StoreFiles.mark(File(temp.root, "a.bin"))
        StoreFiles.note(mark, 4, 40)
        assertEquals(4 to 40L, StoreFiles.resumeAt(part, mark, 100, 10))
        assertNull(StoreFiles.resumeAt(part, mark, 101, 10))       // the list says another size now
        assertNull(StoreFiles.resumeAt(part, mark, 100, 3))        // more parts than the file has
        mark.writeText("nonsense"); assertNull(StoreFiles.resumeAt(part, mark, 100, 10))
        mark.writeText("2:900"); assertNull(StoreFiles.resumeAt(part, mark, 100, 10))
        mark.writeText("0:5"); assertNull(StoreFiles.resumeAt(part, mark, 100, 10))
        mark.delete(); assertNull(StoreFiles.resumeAt(part, mark, 100, 10))
    }

    @Test fun theWrittenStartFeedsTheWholeFileCheck() {
        val head = ByteArray(40) { (it * 7).toByte() }
        val tail = ByteArray(60) { (it * 3).toByte() }
        val part = half(100, head)
        val resumed = MessageDigest.getInstance("SHA-1")
        StoreFiles.rehash(part, 40, resumed)
        resumed.update(tail)
        val whole = MessageDigest.getInstance("SHA-1").digest(head + tail)
        assertArrayEquals(whole, resumed.digest())
    }

    @Test fun aNoteLongerThanTheFileIsAnError() {
        val part = temp.newFile("b.part").also { it.writeBytes(ByteArray(10)) }
        try { StoreFiles.rehash(part, 50, MessageDigest.getInstance("MD5")); org.junit.Assert.fail() } catch (_: java.io.IOException) { }
    }

    @Test fun aCheckSaysWhatItFound() {
        val fmt = { n: Long -> "$n B" }
        assertEquals("Verified: all 12 files are correct", StoreFiles.verdict(true, StoreFiles.Result(12, 0, 0), fmt))
        assertEquals("Verified: 2 of 12 files put right (300 B)", StoreFiles.verdict(true, StoreFiles.Result(12, 2, 300), fmt))
        assertNull(StoreFiles.verdict(false, StoreFiles.Result(12, 2, 300), fmt))
    }

    @Test fun presentMeansThereAndTheSameLength() {
        val f = temp.newFile("c").also { it.writeBytes(ByteArray(5)) }
        assertTrue(StoreFiles.present(f, 5)); assertFalse(StoreFiles.present(f, 6)); assertFalse(StoreFiles.present(File(temp.root, "none"), 0))
    }
}
