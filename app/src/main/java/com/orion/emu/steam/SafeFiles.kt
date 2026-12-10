package com.orion.emu.steam

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Deleting that stays where it was pointed. */
object SafeFiles {

    /**
     * Deletes a file, or a folder with all in it. A link is removed as a link: nothing behind it is touched, unlike
     * with Kotlin's deleteRecursively, which walks into linked folders. Throws when something stays.
     */
    @Throws(IOException::class)
    fun delete(target: File) {
        val path = target.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun isLink(file: File) = Files.isSymbolicLink(file.toPath())
}
