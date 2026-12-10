package com.orion.emu.library

import java.io.File
import java.io.RandomAccessFile
import java.util.Calendar

/** What a program's header says: its bitness, the year it was built and the graphics API it imports. */
data class PeHeader(val bits: Int, val builtYear: Int?, val graphicsApi: String?) {

    /** "32-bit · Direct3D 9" */
    fun summary(): String = listOfNotNull(if (bits > 0) "$bits-bit" else null, graphicsApi).joinToString(" · ")

    companion object {
        private val D3D = mapOf("d3d8" to 8, "d3d9" to 9, "d3d10" to 10, "d3d10_1" to 10, "d3d10core" to 10, "d3d11" to 11, "d3d12" to 12)
        private val OTHERS = listOf("ddraw.dll" to "DirectDraw", "vulkan-1.dll" to "Vulkan", "opengl32.dll" to "OpenGL")

        /** A DLL name written in the program, as plain or two-byte text: how games load the API they pick at run time. */
        private val NAMED = Regex("(?i)d\u0000?3\u0000?d\u0000?(8|9|1\u0000?[012])\u0000?\\.\u0000?d\u0000?l\u0000?l")
        private const val SCAN_LIMIT = 256L shl 20

        fun read(file: File): PeHeader? = runCatching {
            val header = RandomAccessFile(file, "r").use(::parse) ?: return null
            val libraries = HashSet(header.imports)
            val named = HashSet<String>()
            // a Unity program is only a stub; the engine library beside it is what draws
            if ("unityplayer.dll" in libraries) {
                file.absoluteFile.parentFile?.listFiles()?.firstOrNull { it.name.equals("UnityPlayer.dll", true) }?.let { engine ->
                    RandomAccessFile(engine, "r").use(::parse)?.let { libraries.addAll(it.imports) }
                    named.addAll(namedLibraries(engine))
                }
            }
            named.addAll(namedLibraries(file))
            PeHeader(header.bits, header.builtYear, graphicsApi(libraries, named))
        }.getOrNull()

        /**
         * "Direct3D 9", or "Direct3D 9–11" for a program that can load several; other APIs only without Direct3D.
         * [imported] comes from the program's tables. Of the names merely written in it ([named]) only Direct3D 11 and 12
         * above everything imported count: older names are mostly left-overs.
         */
        fun graphicsApi(imported: Set<String>, named: Set<String> = emptySet()): String? {
            fun versionsOf(libraries: Set<String>) = libraries.mapNotNull { D3D[it.removeSuffix(".dll")] }
            val versions = versionsOf(imported).toSortedSet()
            val highest = versions.maxOrNull() ?: 0
            versions.addAll(versionsOf(named).filter { it >= 11 && it > highest })
            return when {
                versions.size > 1 -> "Direct3D ${versions.first()}\u2013${versions.last()}"
                versions.size == 1 -> "Direct3D ${versions.first()}"
                else -> OTHERS.firstOrNull { it.first in imported }?.second
            }
        }

        private fun namedLibraries(file: File): Set<String> {
            val found = HashSet<String>()
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                var carried = ""
                var total = 0L
                while (total < SCAN_LIMIT) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    val text = carried + String(buffer, 0, read, Charsets.ISO_8859_1)
                    // looking for the digit's neighbour first keeps the expression off almost every block
                    if (text.contains('3')) NAMED.findAll(text).forEach { found.add("d3d" + it.groupValues[1].replace("\u0000", "") + ".dll") }
                    carried = text.takeLast(32)
                }
            }
            return found
        }

        private class Parsed(val bits: Int, val builtYear: Int?, val imports: Set<String>)

        private fun parse(raf: RandomAccessFile): Parsed? {
            if (raf.u16(0) != 0x5A4D) return null
            val pe = raf.u32(0x3C)
            if (pe <= 0 || pe + 24 > raf.length() || raf.u32(pe) != 0x4550L) return null
            val bits = when (raf.u16(pe + 4)) {
                0x14C -> 32
                0x8664, 0xAA64 -> 64
                else -> 0
            }
            val sectionCount = raf.u16(pe + 6)
            val stamp = raf.u32(pe + 8)
            val optionalSize = raf.u16(pe + 20)
            val optional = pe + 24
            val wide = raf.u16(optional) == 0x20B
            val directories = optional + if (wide) 112 else 96
            val imageBase = if (wide) raf.u32(optional + 24) or (raf.u32(optional + 28) shl 32) else raf.u32(optional + 28)

            // linkers that make reproducible builds put a hash here, so only a plausible year counts
            val year = Calendar.getInstance().apply { timeInMillis = stamp * 1000 }.get(Calendar.YEAR)
            val now = Calendar.getInstance().get(Calendar.YEAR)
            val builtYear = year.takeIf { stamp > 0 && it in 1996..now }

            val sections = (0 until minOf(sectionCount, 96)).map { i ->
                val at = optional + optionalSize + i * 40L
                Triple(raf.u32(at + 12), maxOf(raf.u32(at + 8), raf.u32(at + 16)), raf.u32(at + 20))
            }
            fun offset(rva: Long): Long? =
                sections.firstOrNull { (start, size, _) -> rva >= start && rva < start + size }?.let { (start, _, raw) -> raw + rva - start }

            val imports = HashSet<String>()
            offset(raf.u32(directories + 8))?.let { table ->
                for (i in 0 until 512) {
                    val nameRva = raf.u32(table + i * 20L + 12)
                    if (nameRva == 0L) break
                    offset(nameRva)?.let { imports.add(raf.text(it).lowercase()) }
                }
            }
            // libraries loaded on first use have a table of their own
            offset(raf.u32(directories + 13 * 8))?.let { table ->
                for (i in 0 until 512) {
                    val at = table + i * 32L
                    var nameRva = raf.u32(at + 4)
                    if (nameRva == 0L) break
                    if (raf.u32(at) and 1L == 0L) nameRva -= imageBase // the old form holds addresses
                    offset(nameRva)?.let { imports.add(raf.text(it).lowercase()) }
                }
            }
            return Parsed(bits, builtYear, imports)
        }

        private fun RandomAccessFile.u16(at: Long): Int {
            seek(at)
            return read() or (read() shl 8)
        }

        private fun RandomAccessFile.u32(at: Long): Long {
            seek(at)
            return (read().toLong() or (read().toLong() shl 8) or (read().toLong() shl 16) or (read().toLong() shl 24)) and 0xFFFFFFFFL
        }

        private fun RandomAccessFile.text(at: Long): String {
            seek(at)
            val out = StringBuilder()
            while (out.length < 128) {
                val c = read()
                if (c <= 0) break
                out.append(c.toChar())
            }
            return out.toString()
        }
    }
}
