package com.orion.emu.library

import java.io.File
import org.json.JSONObject

/**
 * What it takes to put a container back on the build it ran on before a switch to a newer Wine, FEXCore or Box64:
 * a copy of its registry (for Wine) and a note of the two builds. One is kept for each container and kind of
 * build; it is dropped when a later switch replaces it, when the container is no longer on the newer build, or
 * when the older build is removed.
 */
object SwitchUndo {
    const val WINE = "wine"
    const val FEXCORE = "fexcore"
    const val BOX64 = "box64"
    private val KINDS = listOf(WINE, FEXCORE, BOX64)
    private val REGISTRY = listOf("system.reg", "user.reg", "userdef.reg")

    class Entry(val containerId: Int, val containerName: String, val kind: String, val from: String, val to: String, val time: Long)

    /** A container as far as an undo needs to know it: where it is and the builds it is on now. */
    class Target(val id: Int, val name: String, val root: File, val wine: String?, val fexcore: String?, val box64: String?)

    private fun dir(root: File, kind: String) = File(root, ".orion-backup/undo-$kind")

    /** Notes the switch before it is made. Wine also keeps the registry, which a newer Wine brings up to date. */
    fun save(root: File, kind: String, from: String, to: String) {
        val folder = dir(root, kind)
        runCatching {
            folder.deleteRecursively()
            folder.mkdirs()
            if (kind == WINE) for (name in REGISTRY) {
                File(root, ".wine/$name").takeIf { it.isFile }?.copyTo(File(folder, name), overwrite = true)
            }
            File(folder, "undo.json").writeText(JSONObject().put("from", from).put("to", to).put("time", System.currentTimeMillis()).toString())
        }
    }

    /** Puts the saved registry back. */
    fun restoreRegistry(root: File) {
        val folder = dir(root, WINE)
        for (name in REGISTRY) File(folder, name).takeIf { it.isFile }?.copyTo(File(root, ".wine/$name"), overwrite = true)
    }

    fun drop(root: File, kind: String) {
        dir(root, kind).deleteRecursively()
        File(root, ".orion-backup").takeIf { it.isDirectory && it.list().isNullOrEmpty() }?.delete()
    }

    private fun current(c: Target, kind: String): String? = when (kind) {
        WINE -> c.wine
        FEXCORE -> c.fexcore
        else -> c.box64
    }

    /** The switches that can still be undone: the container is on the newer build, and nothing has changed that since. */
    fun list(containers: List<Target>): List<Entry> {
        val found = ArrayList<Entry>()
        for (c in containers) for (kind in KINDS) {
            val file = File(dir(c.root, kind), "undo.json").takeIf { it.isFile } ?: continue
            val note = runCatching { JSONObject(file.readText()) }.getOrNull()
            val from = note?.optString("from").orEmpty()
            val to = note?.optString("to").orEmpty()
            if (note == null || from.isEmpty() || !to.equals(current(c, kind), ignoreCase = true)) {
                drop(c.root, kind)
                continue
            }
            found += Entry(c.id, c.name, kind, from, to, note.optLong("time"))
        }
        return found.sortedByDescending { it.time }
    }

    /** Throws away every undo that goes back to [from], once that build is gone. */
    fun dropAllTo(containers: List<Target>, kind: String, from: String) {
        for (c in containers) {
            val file = File(dir(c.root, kind), "undo.json").takeIf { it.isFile } ?: continue
            if (runCatching { JSONObject(file.readText()).optString("from") }.getOrNull().equals(from, ignoreCase = true)) drop(c.root, kind)
        }
    }
}
