package com.orion.emu.contents

import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Builds made for Winlator Cmod carry its data folder in their files. Orion's replacement is the same length
 * and names the same place under Orion's own folder, as in tools/repath_assets.py.
 */
object OldPaths {
    private const val TAG = "OldPaths"
    private const val OLD_LINK = "com.winlator.cmod"
    private const val NEW_LINK = "com.orion.emu"
    private val OLD = "com.winlator.cmod/".toByteArray(Charsets.US_ASCII)
    private val NEW = "com.orion.emu/././".toByteArray(Charsets.US_ASCII)

    /** Rewrites every file and link under [folder]; links are never followed. Returns how many were changed. */
    @JvmStatic
    fun fix(folder: File): Int {
        var changed = 0
        val block = ByteArray(1 shl 20)
        try {
            Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(path: Path, attributes: BasicFileAttributes): FileVisitResult {
                    try {
                        if (attributes.isSymbolicLink) {
                            val target = Files.readSymbolicLink(path).toString()
                            if (OLD_LINK in target) {
                                Files.delete(path)
                                Files.createSymbolicLink(path, path.fileSystem.getPath(target.replace(OLD_LINK, NEW_LINK)))
                                changed++
                            }
                        } else if (attributes.isRegularFile && patch(path.toFile(), block)) changed++
                    } catch (e: IOException) {
                        Log.w(TAG, "Left as it is: $path", e)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(path: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        } catch (e: IOException) {
            Log.w(TAG, "Could not look through $folder", e)
        }
        return changed
    }

    private fun patch(file: File, block: ByteArray): Boolean {
        val places = ArrayList<Long>()
        file.inputStream().use { input ->
            var kept = 0
            var start = 0L
            while (true) {
                val read = input.read(block, kept, block.size - kept)
                if (read < 0) break
                val held = kept + read
                var at = 0
                while (at <= held - OLD.size) {
                    if (block[at] == OLD[0] && matches(block, at)) {
                        places.add(start + at)
                        at += OLD.size
                    } else at++
                }
                // the end of this block can hold the beginning of the text
                kept = minOf(OLD.size - 1, held - minOf(at, held))
                System.arraycopy(block, held - kept, block, 0, kept)
                start += (held - kept).toLong()
            }
        }
        if (places.isEmpty()) return false
        val written = file.lastModified()
        RandomAccessFile(file, "rw").use { out ->
            places.forEach {
                out.seek(it)
                out.write(NEW)
            }
        }
        file.setLastModified(written)
        return true
    }

    private fun matches(block: ByteArray, at: Int): Boolean {
        for (i in OLD.indices) if (block[at + i] != OLD[i]) return false
        return true
    }
}
