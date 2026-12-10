package com.orion.emu.saves

import java.io.File

/** What a place to back up is measured from, so that it is found again after a game has moved to another container. */
enum class Anchor { USER, GAME, DRIVE, PHONE }

/** A folder or a file that is backed up. [path] is below its anchor; for [Anchor.PHONE] it is the whole path. */
data class SavePlace(val anchor: Anchor, val path: String) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/')

    /** Windows does not tell the spellings of a name apart, so neither does this. */
    val key: String get() = "${anchor.name}:${path.lowercase()}"
}

/** The folders places are measured from: the Windows user and C: drive of the game's container, and the game's own folder. */
class SaveBases(val user: File, val game: File?, val drive: File) {

    /** How [file] is written down, or null for a file that is a base itself and so far too much to back up. */
    fun place(file: File): SavePlace? {
        val path = file.absolutePath.replace('\\', '/').trimEnd('/')
        fun below(base: File?): String? {
            val from = base?.absolutePath?.replace('\\', '/')?.trimEnd('/') ?: return null
            return if (path == from) "" else if (path.startsWith("$from/", ignoreCase = true)) path.substring(from.length + 1) else null
        }
        val anchored = below(user)?.let { SavePlace(Anchor.USER, it) }
            ?: below(game)?.let { SavePlace(Anchor.GAME, it) }
            ?: below(drive)?.let { SavePlace(Anchor.DRIVE, it) }
            ?: SavePlace(Anchor.PHONE, path)
        return anchored.takeIf { it.path.isNotEmpty() }
    }

    /** Where the place is now; null when it cannot be, or when what is written down would leave its anchor. */
    fun file(place: SavePlace): File? {
        val parts = parts(place.path) ?: return null
        val base = when (place.anchor) {
            Anchor.USER -> user
            Anchor.GAME -> game ?: return null
            Anchor.DRIVE -> drive
            Anchor.PHONE -> return File("/" + parts.joinToString("/")).takeIf { place.path.startsWith("/") }
        }
        return below(base, parts)
    }

    companion object {
        /** The parts of a path, or null for an empty one and for one that climbs out. */
        fun parts(path: String): List<String>? {
            val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            return parts.takeIf { list -> list.isNotEmpty() && list.none { it == ".." } }
        }

        /** [base] and the parts below it, spelled as the files on the phone are where they exist already. */
        fun below(base: File, parts: List<String>): File = parts.fold(base) { at, part ->
            val exact = File(at, part)
            if (exact.exists()) exact else at.list()?.firstOrNull { it.equals(part, ignoreCase = true) }?.let { File(at, it) } ?: exact
        }
    }
}
