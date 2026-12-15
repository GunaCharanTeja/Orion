package com.orion.emu.library

import org.json.JSONObject
import java.io.File

/** What the "Add a game" screen shows of a folder: its subfolders and the things Windows can start. */
object ProgramList {

    val PROGRAMS = setOf("exe", "bat", "cmd", "msi", "lnk")

    data class Entry(val file: File, val folder: Boolean, val recommended: Boolean = false, val helper: Boolean = false, val game: Boolean = false)

    private val HELPERS = Regex(
        """(?i)unins\w*|.*redist.*|dxsetup|dotnetfx.*|physx.*|unitycrashhandler\w*|crashpad_handler|crashreport\w*|""" +
            """ue\w*prereq\w*|ue3shader\w*|.*errorhandler.*|language_setup|amd_\w*""",
    )

    /** Files that stores put beside a game. */
    private val STORE_FILES = Regex("""(?i)goggame-\d+\.info|steam_appid\.txt|steam_api(64)?\.dll""")

    /**
     * Programs that can be the game come first, since a game's folder is often full of data folders: the ones the store's
     * own file calls the game, then the others. Then the subfolders, and last the installers and tools.
     */
    fun of(folder: File): List<Entry> {
        val files = folder.listFiles().orEmpty().toList()
        val named = gameTasks(folder)
        // a folder whose name starts with a dot is hidden to the phone, not to the player: it comes after the others
        val folders = files.filter { it.isDirectory }.sortedWith(compareBy({ it.name.startsWith(".") }, { it.name.lowercase() }))
            .map { Entry(it, folder = true, game = looksLikeGame(it)) }
        val programs = files.filter { it.isFile && it.extension.lowercase() in PROGRAMS }.map {
            Entry(it, folder = false, recommended = it.absolutePath.lowercase() in named, helper = HELPERS.matches(it.nameWithoutExtension))
        }.sortedWith(compareByDescending<Entry> { it.recommended }.thenBy { it.helper }.thenByDescending { it.file.length() })
        val (helpers, games) = programs.partition { it.helper && !it.recommended }
        return games + folders + helpers
    }

    private fun looksLikeGame(folder: File): Boolean =
        folder.list()?.any { STORE_FILES.matches(it) } == true

    private class Task(val category: String, val primary: Boolean, val path: String)

    /** The programs a GOG info file here or above lists as the game itself, as lower-case full paths. */
    private fun gameTasks(folder: File): Set<String> {
        var at: File? = folder.absoluteFile
        repeat(4) {
            val here = at ?: return emptySet()
            val infos = here.listFiles { f -> f.name.startsWith("goggame-") && f.name.endsWith(".info") }.orEmpty()
            val tasks = infos.flatMap { info ->
                val json = runCatching { JSONObject(info.readText().removePrefix("﻿")) }.getOrNull()
                val list = json?.optJSONArray("playTasks") ?: return@flatMap emptyList<Task>()
                (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .filter { it.optString("path").isNotEmpty() }
                    .map {
                        Task(it.optString("category"), it.optBoolean("isPrimary"), File(here, it.optString("path").replace('\\', '/')).absolutePath.lowercase())
                    }
            }
            if (tasks.isNotEmpty()) {
                // newer files say what each entry is; older ones only which one is the main one, next to setup tools
                val games = tasks.filter { it.category == "game" }
                    .ifEmpty { tasks.filter { it.primary } }
                    .ifEmpty { tasks.filter { it.category != "document" } }
                return games.map { it.path }.toSet()
            }
            at = here.parentFile
        }
        return emptySet()
    }
}
