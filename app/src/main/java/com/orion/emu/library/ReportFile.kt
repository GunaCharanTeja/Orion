package com.orion.emu.library

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * The file a crash report is: a small zip with one JSON summary and a few text parts, every word of it passed
 * through [Scrub]. It is built from plain values so that it can be tested, and read back so that the player can see
 * what would be sent before agreeing.
 */
object ReportFile {
    const val SUMMARY = "report.json"
    const val STACK = "stack.txt"
    const val WINE = "wine.txt"
    const val SYSTEM = "logcat.txt"

    /** Most of a text part that is kept (its end: the last lines are the ones that matter). */
    const val TEXT_CAP = 64 * 1024

    /** Most of a log file that the programs of a game wrote (DXVK, VKD3D-Proton, DXML, the wrapper); text packs to a tenth in the zip. */
    const val FILE_CAP = 256 * 1024

    /** The whole zip is never larger than this; logs are dropped before the summary is. */
    const val ZIP_CAP = 1_000_000

    class Input(
        val kind: String,
        val at: Long,
        val app: Map<String, String>,
        val device: Map<String, String>,
        val info: Map<String, String>,
        val stack: String?,
        val wine: List<String>,
        val system: List<String>,
        /** The logs that DXVK, VKD3D-Proton, DXML and the wrapper wrote to files of their own, by file name. */
        val files: Map<String, List<String>> = emptyMap(),
    )

    /** Writes the report to [target]; false when even the summary alone would not fit. */
    fun write(input: Input, includeLogs: Boolean, secrets: Collection<String>, target: File): Boolean {
        // the logs go first when the zip is too big: the system part, then the Wine part, then the stack
        val steps = if (includeLogs) listOf(Triple(true, true, true), Triple(true, true, false), Triple(true, false, false), Triple(false, false, false))
        else listOf(Triple(true, false, false), Triple(false, false, false))
        for ((stack, wine, system) in steps) {
            val parts = parts(input, includeLogs, secrets, stack, wine, system)
            val temp = File(target.parentFile, target.name + ".part")
            temp.parentFile?.mkdirs()
            ZipOutputStream(FileOutputStream(temp)).use { zip ->
                for ((name, text) in parts) {
                    zip.putNextEntry(ZipEntry(name).also { it.time = 0 })
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
            if (temp.length() <= ZIP_CAP) return temp.renameTo(target).also { if (!it) temp.delete() }
            temp.delete()
        }
        return false
    }

    private fun parts(input: Input, includeLogs: Boolean, secrets: Collection<String>, stack: Boolean, wine: Boolean, system: Boolean): List<Pair<String, String>> {
        fun clean(text: String) = Scrub.clean(text, secrets)
        fun tail(lines: List<String>, cap: Int = TEXT_CAP) = clean(lines.joinToString("\n")).let { if (it.length > cap) it.takeLast(cap) else it }
        val list = ArrayList<Pair<String, String>>()
        list += SUMMARY to summary(input, includeLogs, secrets)
        if (stack && !input.stack.isNullOrBlank()) list += STACK to clean(input.stack).let { if (it.length > TEXT_CAP) it.take(TEXT_CAP) else it }
        if (wine && input.wine.isNotEmpty()) list += WINE to tail(input.wine)
        if (wine) for ((name, lines) in input.files) if (lines.isNotEmpty()) list += name to tail(lines, FILE_CAP)
        if (system && input.system.isNotEmpty()) list += SYSTEM to tail(input.system)
        return list
    }

    private fun summary(input: Input, includeLogs: Boolean, secrets: Collection<String>): String {
        fun section(map: Map<String, String>) = JSONObject().also { json -> map.forEach { (key, value) -> json.put(key, Scrub.clean(value, secrets).take(300)) } }
        return JSONObject()
            .put("schema", Reports.SCHEMA)
            .put("kind", input.kind)
            // to the minute, in UTC: enough to line a report up with a release, not to say when someone plays
            .put("time", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(input.at)))
            .put("logs", includeLogs)
            .put("app", section(input.app))
            .put("device", section(input.device))
            .put("details", section(input.info))
            .toString(2)
    }

    /**
     * Names what repeats: the same kind of crash from the same place, or the same game ending the same way. Times,
     * addresses and line numbers are left out so that two reports of one fault give one signature.
     */
    fun signature(kind: String, stack: String?, info: Map<String, String>): String {
        val where = stack.orEmpty().lineSequence().map { it.trim() }.filter { it.startsWith("at ") || it.contains("Exception") || it.contains("Error") }
            .take(6).joinToString("|") { it.replace(Regex("\\(.*?\\)"), "").replace(Regex("0x[0-9a-fA-F]+"), "") }
        val keys = listOf("status", "reason", "game", "store", "id").joinToString("|") { info[it].orEmpty() }
        val digest = MessageDigest.getInstance("SHA-256").digest("$kind|$where|$keys".toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** The parts of a report and how long each is, for showing what would be sent. */
    fun entries(file: File): List<Pair<String, Long>> = runCatching {
        ZipFile(file).use { zip -> zip.entries().asSequence().map { it.name to it.size }.toList() }
    }.getOrDefault(emptyList())

    fun text(file: File, name: String): String? = runCatching {
        ZipFile(file).use { zip -> zip.getEntry(name)?.let { zip.getInputStream(it).readBytes().toString(Charsets.UTF_8) } }
    }.getOrNull()
}
