package com.orion.emu.saves

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

enum class BackupKind(val title: String) { MANUAL("Made by you"), AUTO("After playing"), SAFETY("Before a restore") }

/** What a backup holds of one place. */
data class Held(val place: SavePlace, val folder: Boolean, val files: Int, val bytes: Long)

data class Manifest(val game: String, val taken: Long, val kind: BackupKind, val held: List<Held>) {
    val files: Int get() = held.sumOf { it.files }
    val bytes: Long get() = held.sumOf { it.bytes }
}

/** How much lies at a place, and when it was last written. */
data class Tally(val files: Int, val bytes: Long, val newest: Long)

/**
 * A backup is a plain zip: a list of its places in [LIST] and the files of the n-th place below "pn/". It can be opened
 * with any unzip program, so the saves are never locked in.
 */
object SaveArchive {

    const val LIST = "orion-save.json"
    private const val MOST_FILES = 20_000
    private const val MOST_BYTES = 2L * 1024 * 1024 * 1024

    /** Every file at [root], by its path below it; a file is its own single entry. Links inside a folder are not followed. */
    private fun walk(root: File): List<Pair<String, File>> {
        if (!root.exists()) return emptyList()
        if (root.isFile) return listOf(root.name to root)
        val start = root.canonicalFile.toPath()
        val found = ArrayList<Pair<String, File>>()
        var bytes = 0L
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    bytes += attrs.size()
                    found.add(start.relativize(file).toString().replace('\\', '/') to file.toFile())
                    if (found.size > MOST_FILES || bytes > MOST_BYTES) throw TooMuch(root.name)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return found
    }

    class TooMuch(name: String) : IOException("$name holds too much for a save backup. Choose the folders the saves are in.")

    /** Null when the place holds more than a backup takes. */
    fun measure(root: File): Tally? = try {
        val files = walk(root)
        Tally(files.size, files.sumOf { it.second.length() }, files.maxOfOrNull { it.second.lastModified() } ?: 0)
    } catch (_: TooMuch) {
        null
    }

    /** Writes the places that have files into [target]. The zip appears whole or not at all. */
    fun write(target: File, game: String, kind: BackupKind, taken: Long, places: List<SavePlace>, bases: SaveBases): Manifest {
        val present = places.mapNotNull { place ->
            val root = bases.file(place) ?: return@mapNotNull null
            val files = walk(root)
            if (files.isEmpty()) null else Triple(place, root.isDirectory, files)
        }
        if (present.isEmpty()) throw IOException("None of the chosen places has a file in it.")
        if (present.sumOf { p -> p.third.sumOf { it.second.length() } } > MOST_BYTES) throw TooMuch(game)
        val parent = target.parentFile ?: throw IOException("There is nowhere to put the backup.")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("The backup folder cannot be made.")
        val part = File(parent, target.name + ".part")
        try {
            val held = ArrayList<Held>()
            ZipOutputStream(part.outputStream().buffered()).use { zip ->
                present.forEachIndexed { index, (place, folder, files) ->
                    var bytes = 0L
                    for ((name, file) in files) {
                        zip.putNextEntry(ZipEntry("p$index/$name").apply { time = file.lastModified() })
                        bytes += file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    held.add(Held(place, folder, files.size, bytes))
                }
                zip.putNextEntry(ZipEntry(LIST))
                zip.write(encode(Manifest(game, taken, kind, held)).toByteArray())
                zip.closeEntry()
            }
            if (!part.renameTo(target)) throw IOException("The backup could not be put in place.")
            return Manifest(game, taken, kind, held)
        } finally {
            part.delete()
        }
    }

    /** Null for a zip that is no backup of Orion's. */
    fun read(zip: File): Manifest? = runCatching {
        ZipFile(zip).use { open -> open.getEntry(LIST)?.let { entry -> decode(open.getInputStream(entry).use { it.readBytes() }.decodeToString()) } }
    }.getOrNull()

    /**
     * Puts the backup's files back where they came from, over the ones there are. Files it does not hold are left alone,
     * unless [exactly] asks for its folders to be as they were. Returns how many files were written.
     */
    fun restore(zip: File, bases: SaveBases, exactly: Boolean = false): Int {
        val manifest = read(zip) ?: throw IOException("This backup cannot be read.")
        val targets = manifest.held.map { bases.file(it.place) ?: throw IOException("Orion cannot tell where ${it.place.name} belongs now.") }
        var written = 0
        val put = HashSet<String>()
        ZipFile(zip).use { open ->
            for (entry in open.entries()) {
                if (entry.isDirectory || entry.name == LIST) continue
                val index = entry.name.substringBefore('/').removePrefix("p").toIntOrNull() ?: continue
                val held = manifest.held.getOrNull(index) ?: continue
                val inside = SaveBases.parts(entry.name.substringAfter('/')) ?: throw IOException("This backup names a file outside its folder.")
                val target = if (held.folder) SaveBases.below(targets[index], inside) else targets[index]
                val parent = target.parentFile ?: continue
                if (!parent.isDirectory && !parent.mkdirs()) throw IOException("${parent.name} cannot be made.")
                val part = File(parent, target.name + ".orion-part")
                try {
                    open.getInputStream(entry).use { from -> part.outputStream().use { from.copyTo(it) } }
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                    }
                    if (entry.time > 0) target.setLastModified(entry.time)
                    put.add("$index/${inside.joinToString("/").lowercase()}")
                    written++
                } finally {
                    part.delete()
                }
            }
        }
        // only once everything is written: a backup that fails half way takes nothing away
        if (exactly) manifest.held.forEachIndexed { index, held ->
            if (held.folder) walk(targets[index]).filter { "$index/${it.first.lowercase()}" !in put }.forEach { it.second.delete() }
        }
        return written
    }

    private fun encode(manifest: Manifest): String = JSONObject()
        .put("format", 1).put("game", manifest.game).put("taken", manifest.taken).put("kind", manifest.kind.name)
        .put("places", JSONArray(manifest.held.map {
            JSONObject().put("anchor", it.place.anchor.name).put("path", it.place.path).put("folder", it.folder).put("files", it.files).put("bytes", it.bytes)
        }))
        .toString()

    private fun decode(text: String): Manifest {
        val j = JSONObject(text)
        val places = j.getJSONArray("places")
        return Manifest(
            j.optString("game"), j.getLong("taken"), BackupKind.entries.firstOrNull { it.name == j.optString("kind") } ?: BackupKind.MANUAL,
            (0 until places.length()).map { index ->
                val p = places.getJSONObject(index)
                Held(SavePlace(Anchor.valueOf(p.getString("anchor")), p.getString("path")), p.getBoolean("folder"), p.optInt("files"), p.optLong("bytes"))
            },
        )
    }
}
