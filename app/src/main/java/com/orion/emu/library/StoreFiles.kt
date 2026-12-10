package com.orion.emu.library

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** What the Epic and GOG installers share about files: how a half-written one is picked up again, and what a check found. */
object StoreFiles {
    /** What an install did: the files it looked at, the ones it had to put right, and the bytes it fetched for that. */
    class Result(val checked: Int, val repaired: Int, val fetchedBytes: Long)

    /** What a check says in a line (as Steam does); null when nothing was asked to be checked. */
    fun verdict(asked: Boolean, result: Result, size: (Long) -> String): String? = when {
        !asked -> null
        result.repaired == 0 -> "Verified: all ${result.checked} files are correct"
        else -> "Verified: ${result.repaired} of ${result.checked} files put right (${size(result.fetchedBytes)})"
    }

    /** Where the progress of a half-written file is noted. */
    fun mark(place: File) = File(place.path + ".orion-at")

    /**
     * How far a half-written [part] can be trusted to hold: the number of parts and the bytes, from its note. Null when there is
     * no believable note, or the file is not the size it was made to be.
     */
    fun resumeAt(part: File, mark: File, size: Long, partCount: Int): Pair<Int, Long>? {
        if (!part.isFile || part.length() != size) return null
        val bits = runCatching { mark.readText().trim().split(':') }.getOrNull() ?: return null
        if (bits.size != 2) return null
        val parts = bits[0].toIntOrNull() ?: return null
        val bytes = bits[1].toLongOrNull() ?: return null
        if (parts < 0 || parts > partCount || bytes < 0 || bytes > size) return null
        if (parts == 0 && bytes != 0L) return null
        return parts to bytes
    }

    fun note(mark: File, parts: Int, bytes: Long) {
        runCatching { mark.writeText("$parts:$bytes") }
    }

    /** Feeds the first [upTo] bytes the file holds into [digest], so that the whole-file check can go on from there. */
    fun rehash(part: File, upTo: Long, digest: MessageDigest?) {
        if (digest == null) return
        RandomAccessFile(part, "r").use { input ->
            val buffer = ByteArray(1 shl 16)
            var left = upTo
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n < 0) throw java.io.IOException("A half-written file is shorter than its note says")
                digest.update(buffer, 0, n)
                left -= n
            }
        }
    }

    /** Whether the file is there and as long as the list says: the quick look before going on with what the journal calls done. */
    fun present(file: File, size: Long) = file.isFile && file.length() == size
}
