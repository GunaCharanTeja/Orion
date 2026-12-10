package com.orion.emu.saves

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** A place that was written to since the game was last started: very likely where it keeps its saves or settings. */
data class Found(val place: SavePlace, val folder: Boolean, val files: Int, val newest: Long)

/** Looks for what changed, so that saves can be found without knowing where a game puts them. */
object SaveFinder {

    private val PASSED_FOLDERS = setOf(
        "temp", "tmp", "cache", "caches", "shadercache", "shader cache", "shaders", "gpucache", "d3dscache", "logs", "log",
        "crashes", "crashdumps", "crashreports", "dumps", "microsoft",
    )
    private val PASSED_ENDINGS = setOf("log", "tmp", "dmp", "mdmp", "etl", "cache", "dxvk-cache", "pdb", "toc", "upk")
    private val SAVE_WORDS = listOf("save", "profile", "userdata")
    /** Written at every start by what starts the game, not by the game. */
    private val PASSED_NAMES = setOf("steam_appid.txt", "desktop.ini", "thumbs.db")
    private const val MOST_SEEN = 40_000
    private const val MOST_OFFERED = 24

    /**
     * [extra] are folders beyond the container and the game that may hold saves. Places already in [chosen], and places
     * inside one of them, are not offered again.
     */
    fun changed(since: Long, bases: SaveBases, extra: List<File> = emptyList(), chosen: List<SavePlace> = emptyList()): List<Found> {
        if (since <= 0) return emptyList()
        // a folder and how many of its names, after it, make up one place
        val roots = buildList<Pair<File, (List<String>) -> Int>> {
            val usual: (List<String>) -> Int = { names -> if (names[0].lowercase() in setOf("my games", "saved games")) 2 else 1 }
            listOf("Documents", "Saved Games", "AppData/Roaming").forEach { add(SaveBases.below(bases.user, it.split('/')) to usual) }
            add(SaveBases.below(bases.user, listOf("AppData", "Local")) to usual)
            // Unity puts a company's folder first and the game's inside it
            add(SaveBases.below(bases.user, listOf("AppData", "LocalLow")) to { _: List<String> -> 2 })
            add(SaveBases.below(bases.drive, listOf("users", "Public", "Documents")) to usual)
            add(SaveBases.below(bases.drive, listOf("ProgramData")) to usual)
            extra.forEach { add(it to { _: List<String> -> 1 }) }
        }
        val found = LinkedHashMap<String, Found>()
        fun offer(file: File, times: List<Long>) {
            val place = bases.place(file) ?: return
            // Valve's client keeps its own things there
            if (place.anchor == Anchor.USER && place.path.equals("AppData/Local/Steam", ignoreCase = true)) return
            if (chosen.any { place.key == it.key || place.key.startsWith(it.key + "/") }) return
            val before = found[place.key]
            found[place.key] = Found(place, file.isDirectory, (before?.files ?: 0) + times.size, maxOf(before?.newest ?: 0, times.max()))
        }
        for ((root, depth) in roots) {
            written(root, since).groupBy { (names, _) -> names.take(minOf(depth(names), names.size)) }.forEach { (head, files) ->
                offer(SaveBases.below(root, head), files.map { it.second })
            }
        }
        // Inside the game's own folder lies the whole game, so only narrow places are offered there: a folder named for
        // saves, or a folder with nothing but files in it, and otherwise the written files one by one.
        bases.game?.let { game ->
            written(game, since).groupBy { (names, _) ->
                val folders = names.dropLast(1)
                val named = folders.indexOfFirst { folder -> SAVE_WORDS.any { folder.contains(it, true) } }
                when {
                    named >= 0 -> folders.take(named + 1)
                    folders.isNotEmpty() && SaveBases.below(game, folders).listFiles()?.none { it.isDirectory } == true -> folders
                    else -> names
                }
            }.forEach { (head, files) -> offer(SaveBases.below(game, head), files.map { it.second }) }
        }
        return found.values.sortedByDescending { it.newest }.take(MOST_OFFERED)
    }

    /** The files below [root] written since [since], as their names below it and their times. */
    private fun written(root: File, since: Long): List<Pair<List<String>, Long>> {
        if (!root.isDirectory) return emptyList()
        val start = root.toPath()
        val files = ArrayList<Pair<List<String>, Long>>()
        var seen = 0
        runCatching {
            Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (dir != start && dir.fileName.toString().lowercase() in PASSED_FOLDERS) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (++seen > MOST_SEEN) return FileVisitResult.TERMINATE
                    val name = file.fileName.toString()
                    val time = attrs.lastModifiedTime().toMillis()
                    if (attrs.isRegularFile && time >= since && name.lowercase() !in PASSED_NAMES &&
                        name.substringAfterLast('.', "").lowercase() !in PASSED_ENDINGS
                    ) {
                        files.add(start.relativize(file).map { it.toString() } to time)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
        return files
    }
}
