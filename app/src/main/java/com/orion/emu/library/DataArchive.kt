package com.orion.emu.library

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Everything Orion keeps in its hidden data folder (settings, cache and downloaded system files), as one zip. */
object DataArchive {

    private val LEFT_OUT = setOf("lib", "code_cache")
    private const val MEDIUM = 5

    fun export(context: Context, out: OutputStream) {
        val root = File(context.applicationInfo.dataDir)
        ZipOutputStream(out).use { zip ->
            zip.setLevel(MEDIUM)
            root.walkTopDown()
                .onEnter { it == root || it.name !in LEFT_OUT }
                .filter { it.isFile }
                .forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(root).path.replace(File.separatorChar, '/')))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
        }
    }

    fun unpack(context: Context, input: InputStream) {
        val root = File(context.applicationInfo.dataDir).canonicalFile
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val target = File(root, entry.name).canonicalFile
                require(target.path.startsWith(root.path + File.separator)) { "This is not an Orion export" }
                target.parentFile?.mkdirs()
                target.outputStream().use { zip.copyTo(it) }
            }
        }
    }
}
