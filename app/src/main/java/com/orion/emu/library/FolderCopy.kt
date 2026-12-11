package com.orion.emu.library

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Copies a game's folder from one storage to another, where it cannot simply be renamed. */
object FolderCopy {

    /** The folder that holds a whole game: its own, or the one above when its engine lies beside it. */
    fun wholeFolder(program: File): File? {
        val own = GameFiles.gameFolder(program) ?: return null
        val above = own.parentFile ?: return own
        return if (File(above, "Engine/Binaries").isDirectory) above else own
    }

    /**
     * Copies everything in [from] into [to], which must not be there yet. A link stays a link. Every file is checked to
     * have arrived whole. [copied] hears of bytes as they go; [check] throws to stop.
     */
    @Throws(IOException::class)
    fun copy(from: File, to: File, copied: (Long) -> Unit = {}, check: () -> Unit = {}) {
        if (to.exists()) throw IOException("${to.name} is already there")
        val source = from.toPath()
        val target = to.toPath()
        val buffer = ByteArray(1 shl 20)
        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                check()
                Files.createDirectory(target.resolve(source.relativize(dir)))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                check()
                val made = target.resolve(source.relativize(file))
                if (attrs.isSymbolicLink) {
                    try {
                        Files.createSymbolicLink(made, Files.readSymbolicLink(file))
                        return FileVisitResult.CONTINUE
                    } catch (e: Exception) {
                        // External SD cards / USB OTG drives formatted as FAT32/exFAT cannot hold POSIX symlinks.
                        val resolved = runCatching { file.toFile().canonicalFile }.getOrNull()
                        if (resolved != null && resolved.isFile && resolved.canonicalPath.startsWith(from.canonicalPath + File.separator)) {
                            val relTarget = resolved
                            val out = made.toFile()
                            relTarget.inputStream().use { input ->
                                out.outputStream().use { output -> input.copyTo(output) }
                            }
                            return FileVisitResult.CONTINUE
                        }
                        if (e is IOException) throw e
                        throw IOException("Cannot copy link ${file.fileName} to external storage", e)
                    }
                }
                val old = file.toFile()
                val new = made.toFile()
                var written = 0L
                old.inputStream().use { input ->
                    new.outputStream().use { output ->
                        while (true) {
                            check()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            written += n
                            copied(n.toLong())
                        }
                    }
                }
                if (written != attrs.size() || new.length() != written) throw IOException("${old.name} did not arrive whole")
                new.setLastModified(old.lastModified())
                if (old.canExecute()) new.setExecutable(true)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** The file at [relative] under [folder], spelt as the files themselves spell it: Windows does not mind the case. */
    fun spelt(folder: File, relative: String): File = relative.split('/').filter { it.isNotEmpty() }.fold(folder) { at, part ->
        val names = at.list().orEmpty()
        File(at, names.firstOrNull { it == part } ?: names.firstOrNull { it.equals(part, ignoreCase = true) } ?: part)
    }
}
