package com.orion.emu.library

/** Windows paths and the drive letters a container maps to Android folders. */
object DosPaths {

    data class Drive(val letter: Char, val target: String)

    /** The container's drive string, "F:/storage/emulated/0D:/storage/emulated/0/Download". */
    fun parse(drives: String): List<Drive> {
        val colons = drives.indices.filter { drives[it] == ':' && it > 0 }
        return colons.mapIndexed { i, colon ->
            val end = if (i + 1 < colons.size) colons[i + 1] - 1 else drives.length
            Drive(drives[colon - 1], drives.substring(colon + 1, end))
        }
    }

    fun format(drives: List<Drive>): String = drives.joinToString("") { "${it.letter}:${it.target}" }

    /** The Windows path of an Android file through the closest drive, or null when no drive reaches it. */
    fun toDos(path: String, drives: List<Drive>): String? {
        val drive = drives.filter { it.target.isNotEmpty() && (path == it.target || path.startsWith(it.target.trimEnd('/') + "/")) }
            .maxByOrNull { it.target.length } ?: return null
        return "${drive.letter}:\\" + path.removePrefix(drive.target.trimEnd('/')).trimStart('/').replace('/', '\\')
    }

    fun toAndroid(dos: String, drives: List<Drive>): String? {
        if (dos.length < 2 || dos[1] != ':') return null
        val drive = drives.firstOrNull { it.letter.equals(dos[0], ignoreCase = true) } ?: return null
        val rest = dos.substring(2).replace('\\', '/').trim('/')
        return if (rest.isEmpty()) drive.target else drive.target.trimEnd('/') + "/" + rest
    }

    /** The drives with one added for [path] when none reaches it: the whole card or phone storage it is on. */
    fun reaching(path: String, drives: List<Drive>): List<Drive> {
        if (toDos(path, drives) != null) return drives
        val parts = path.split('/')
        val target = when {
            path.startsWith("/storage/emulated/") && parts.size > 4 -> parts.take(4).joinToString("/")
            path.startsWith("/storage/") && parts.size > 3 -> parts.take(3).joinToString("/")
            path.startsWith("/mnt/media_rw/") && parts.size > 4 -> parts.take(4).joinToString("/")
            else -> path.substringBeforeLast('/')
        }
        val letter = "EFGHIJKLMNOPQRSTUVWXY".firstOrNull { c -> drives.none { it.letter.equals(c, true) } }
            ?: error("no drive letter is free")
        return drives + Drive(letter, target)
    }

    /** The drives with the container's own drive C, which its drive string does not name. */
    fun withC(drives: List<Drive>, driveC: String): List<Drive> = listOf(Drive('C', driveC)) + drives.filterNot { it.letter.equals('C', true) }

    /**
     * A shortcut's Exec line pointed at another path to the same program, keeping what stands before it and any
     * arguments behind it; null when the line does not name [program].
     */
    fun retargeted(line: String, program: String, dos: String): String? {
        val start = line.lastIndexOf("wine ")
        if (!line.startsWith("Exec=") || start < 0) return null
        val name = execValue(program)
        val at = line.lastIndexOf(name, ignoreCase = true).takeIf { it > start } ?: return null
        var rest = line.substring(at + name.length)
        var quote = ""
        if (rest.startsWith("\"")) {
            quote = "\""
            rest = rest.substring(1)
        }
        return line.substring(0, start + 5) + quote + execValue(dos) + quote + rest
    }

    /** A path as a shortcut's Exec line holds it: every backslash four times, two more before every space. */
    fun execValue(dos: String): String = dos.replace("\\", "\\\\\\\\").replace(" ", "\\\\ ")

    fun desktopFile(name: String, winePrefix: String, dos: String): String =
        "[Desktop Entry]\nName=$name\nExec=env WINEPREFIX=\"$winePrefix\" wine ${execValue(dos)}\nType=Application\nStartupNotify=true\n"

    /** A name that can be a file name here and in Windows. */
    fun fileName(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|=\u0000-\u001f]"""), " ").replace(Regex("""\s+"""), " ").trim(' ', '.').take(100).trim().ifEmpty { "Game" }

    fun unusedName(wanted: String, taken: (String) -> Boolean): String =
        if (!taken(wanted)) wanted else generateSequence(2) { it + 1 }.map { "$wanted ($it)" }.first { !taken(it) }
}
