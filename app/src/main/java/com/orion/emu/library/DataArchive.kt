package com.orion.emu.library

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Everything Orion keeps in its hidden data folder (settings, cache and downloads), as one zip. */
object DataArchive {

    private val LEFT_OUT = setOf("lib", "code_cache")
    private const val BUFFER = 1 shl 20

    private val SIGN_IN = setOf("shared_prefs/epic_account.xml", "shared_prefs/gog_account.xml", "shared_prefs/steam_account.xml")

    private fun linked(file: File) = Files.isSymbolicLink(file.toPath())

    private fun files(root: File): List<File> =
        root.walkTopDown()
            .onEnter { it == root || (!linked(it) && it.name !in LEFT_OUT) }
            .filter { it.isFile && !linked(it) && it.relativeTo(root).path.replace(File.separatorChar, '/') !in SIGN_IN }
            .toList()

    /** How many bytes a backup of the data folder will take, before zipping. */
    fun size(context: Context): Long = files(File(context.applicationInfo.dataDir)).sumOf { it.length() }

    /** Writes the zip without compressing it. [progress] gets the percentage done, after each block. */
    fun export(context: Context, out: OutputStream, progress: (Int) -> Unit = {}) {
        val root = File(context.applicationInfo.dataDir)
        val all = files(root)
        val total = all.sumOf { it.length() }.coerceAtLeast(1L)
        var done = 0L
        val buffer = ByteArray(BUFFER)
        ZipOutputStream(BufferedOutputStream(out, BUFFER)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            for (file in all) {
                zip.putNextEntry(ZipEntry(file.relativeTo(root).path.replace(File.separatorChar, '/')))
                file.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        zip.write(buffer, 0, n)
                        done += n
                        progress((done * 100 / total).toInt().coerceAtMost(100))
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private fun compiled(name: String) = name.startsWith("cache/oat") || name.startsWith("code_cache/")

    fun unpack(context: Context, input: InputStream): Int {
        val root = File(context.applicationInfo.dataDir).canonicalFile
        var failed = 0
        ZipInputStream(BufferedInputStream(input, BUFFER)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || compiled(entry.name)) continue
                val target = File(root, entry.name).canonicalFile
                require(target.path.startsWith(root.path + File.separator)) { "This is not an Orion backup" }
                try {
                    target.parentFile?.mkdirs()
                    if (target.exists()) target.delete()
                    target.outputStream().buffered(BUFFER).use { zip.copyTo(it, BUFFER) }
                } catch (e: IOException) {
                    failed++
                }
            }
        }
        return failed
    }
}
