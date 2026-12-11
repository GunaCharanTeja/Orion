package com.orion.emu.library

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException

/**
 * What deleting a game from the phone for good would take with it. Orion only ever deletes a folder that is plainly
 * the game's own: never a shared place such as Download, never a drive, never one that another game starts from.
 */
object GameFiles {

    sealed interface Plan {
        data class Folder(val folder: File, val files: Int, val bytes: Long) : Plan
        data class Refused(val why: String) : Plan
    }

    /** Folders a build puts its programs in; the game is the folder above them. */
    private val BUILD_FOLDERS = setOf(
        "bin", "bin32", "bin64", "binaries", "win32", "win64", "x64", "x86", "system", "retail", "shipping", "shippingpc",
    )

    /** Folders of the phone or of a card that hold much besides one game. */
    private val SHARED = setOf(
        "alarms", "android", "audiobooks", "dcim", "documents", "download", "downloads", "games", "movies", "music",
        "notifications", "orion", "oriongames", "pictures", "podcasts", "recordings", "ringtones", "steam", "steamapps", "common",
    )

    /** The same of a Windows drive inside a container. */
    private val WINDOWS_SHARED = setOf("program files", "program files (x86)", "programdata", "users", "windows", "games", "gog games")

    /** Store subfolders inside OrionGames that hold many games rather than a single title. */
    private val STORE_ROOTS = setOf("steam", "epic", "gog")

    fun gameFolder(program: File): File? {
        var folder = program.absoluteFile.parentFile ?: return null
        while (folder.name.lowercase() in BUILD_FOLDERS) folder = folder.parentFile ?: return null
        return folder
    }

    /**
     * Why [folder] must not be deleted, or null when it may be. [storage] are the roots of the phone's and cards'
     * shared storage, [drives] the folders containers show as drives, [others] the programs of the other games.
     */
    fun refusal(folder: File, storage: List<File>, drives: List<File>, others: List<File>): String? {
        fun norm(file: File) = file.absoluteFile.path.replace(File.separatorChar, '/').trimEnd('/')
        val path = norm(folder)
        fun holds(file: File) = norm(file).let { it == path || it.startsWith("$path/") }
        val parts = path.split('/')
        val inContainer = parts.indexOf("drive_c")
        if (inContainer >= 0) {
            val below = parts.drop(inContainer + 1).map { it.lowercase() }
            if (below.isEmpty() || below[0] == "windows" || (below.size == 1 && below[0] in WINDOWS_SHARED)) {
                return "The program lies in a folder Windows itself uses."
            }
        } else {
            val root = storage.map(::norm).filter { path.startsWith("$it/") }.maxByOrNull { it.length }
                ?: return "The program does not lie in the phone's storage, external storage, or a container."
            val below = path.removePrefix("$root/").split('/')
            if (below.size == 1 && below[0].lowercase() in SHARED) return "The program lies directly in ${below[0]}, which holds more than this game."
            if (below.size == 2 && below[0].equals("oriongames", true) && below[1].lowercase() in STORE_ROOTS) {
                return "The program lies directly in OrionGames/${below[1]}, which holds more than this game."
            }
            if (below[0].equals("android", true)) return "The program lies in a folder Android manages."
        }
        if (drives.any { holds(it) }) return "The folder is a drive of a container, or holds one."
        if (storage.any { holds(it) }) return "That would be the whole storage."
        if (others.any { holds(it) }) return "Another game in your library starts from this folder."
        return null
    }

    /** Counted without following links. */
    fun measure(folder: File): Pair<Int, Long> {
        var files = 0
        var bytes = 0L
        runCatching {
            Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    files++
                    if (attrs.isRegularFile) bytes += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException?) = FileVisitResult.CONTINUE
            })
        }
        return files to bytes
    }
}
