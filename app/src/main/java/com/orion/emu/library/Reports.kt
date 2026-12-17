package com.orion.emu.library

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.preference.PreferenceManager
import com.orion.emu.BuildConfig
import com.orion.emu.core.Callback
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Crash reports, sent to Orion's developers only after the player has agreed, once. A report is made when Orion
 * stops with an error, when the system kills it for memory or for not answering, or when a game's program ends in a
 * way that is not a normal exit. It waits as a small file until it is sent, and a report that is sent is deleted.
 * Without an address in the build ([available] false) none of this is seen or done.
 */
object Reports {
    const val SCHEMA = 1
    private const val MAX_WAITING = 10
    private const val MAX_AGE_MS = 14L * 24 * 3600 * 1000
    private const val REPEAT_MS = 7L * 24 * 3600 * 1000
    private const val PER_DAY = 5
    private const val KEPT_LINES = 600

    enum class Consent { UNASKED, YES, NO }

    private const val CONSENT = "reports_consent"
    private const val LOGS = "reports_logs"
    private const val SENT = "reports_sent_at"
    private const val SEEN = "reports_seen"
    private const val DAY = "reports_day"
    private const val EXITS = "reports_exits_seen"

    val endpoint: String get() = BuildConfig.REPORT_URL.trim()

    /**
     * Whether this build knows where reports go. When it does not, there is no option, no question and no report.
     * Only https is taken, except in a debug build, which may use the test receiver on the computer over adb reverse.
     */
    val available: Boolean get() = endpoint.startsWith("https://") || (BuildConfig.DEBUG && endpoint.startsWith("http://127.0.0.1:"))

    /** What a program in the game prints, kept a little while so that a report can say what happened just before. */
    val ring = LineRing(KEPT_LINES)

    /** Where the programs of the running game write their own log files, and when it started; null when they do not. */
    @Volatile
    var componentLogs: Pair<File, Long>? = null

    /** The end of each log file written since the game started: DXVK, VKD3D-Proton, DXML and the wrapper name them as they like, all ending in .log. */
    private fun fileLogs(): Map<String, List<String>> = runCatching {
        val (folder, since) = componentLogs ?: return emptyMap()
        val found = LinkedHashMap<String, List<String>>()
        for (file in folder.listFiles { f -> f.isFile && f.name.endsWith(".log") && f.lastModified() >= since }.orEmpty().sortedBy { it.name }.take(6)) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val size = raf.length()
                val keep = minOf(size, ReportFile.FILE_CAP.toLong())
                val bytes = ByteArray(keep.toInt())
                raf.seek(size - keep)
                raf.readFully(bytes)
                found[file.name] = String(bytes, Charsets.UTF_8).lines()
            }
        }
        found
    }.getOrDefault(emptyMap())

    /** What is known of the game that is running, for the report's details; set when it starts. */
    @Volatile
    var session: Map<String, String> = emptyMap()

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    fun consent(context: Context): Consent = when (prefs(context).getString(CONSENT, null)) {
        "yes" -> Consent.YES
        "no" -> Consent.NO
        else -> Consent.UNASKED
    }

    fun setConsent(context: Context, value: Consent) {
        prefs(context).edit().putString(CONSENT, when (value) { Consent.YES -> "yes"; Consent.NO -> "no"; Consent.UNASKED -> "" }).apply()
        if (value == Consent.NO) {
            discard(context)
            ring.clear()
        }
        if (value == Consent.YES) Thread { sendWaiting(context) }.start()
    }

    /** Whether the logs of a run that went wrong go with its report; on once the player has agreed, off by their choice. */
    fun includeLogs(context: Context) = prefs(context).getBoolean(LOGS, true)

    fun setIncludeLogs(context: Context, value: Boolean) = prefs(context).edit().putBoolean(LOGS, value).apply()

    /** Whether what a game prints is kept for a report: from the start until the player says no. */
    fun capturing(context: Context) = available && consent(context) != Consent.NO

    fun lastSent(context: Context): Long = prefs(context).getLong(SENT, 0)

    private fun folder(context: Context) = File(context.applicationContext.filesDir, "reports/waiting").also { it.mkdirs() }

    fun waiting(context: Context): List<File> = folder(context).listFiles { f -> f.name.endsWith(".zip") }.orEmpty().sortedBy { it.name }

    /** The player has not been asked yet and something is waiting that the question can be about. */
    fun needsAnswer(context: Context) = available && consent(context) == Consent.UNASKED && waiting(context).isNotEmpty()

    fun discard(context: Context) = waiting(context).forEach { it.delete() }

    private fun secrets(): List<String> = BuildConfig.MANIFEST_URLS.split(',', ' ', '\n').map { it.trim() }.filter { it.length >= 8 } + endpoint

    fun deviceInfo(): Map<String, String> = linkedMapOf(
        "maker" to Build.MANUFACTURER.orEmpty(),
        "model" to Build.MODEL.orEmpty(),
        "android" to "${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})",
        "chip" to (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else Build.HARDWARE.orEmpty()),
        "abi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: ""),
    )

    fun appInfo(): Map<String, String> = linkedMapOf(
        "version" to BuildConfig.VERSION_NAME, "code" to BuildConfig.VERSION_CODE.toString(),
        "channel" to BuildConfig.MANIFEST_CHANNEL, "build" to BuildConfig.BUILD_TYPE,
    )

    /**
     * Makes a report and leaves it waiting. Returns the file, or null when nothing was made: no address in the
     * build, the player said no, the same fault was already reported this week, or the day's few were used.
     * Safe to call from a dying process: it never throws.
     */
    fun record(context: Context, kind: String, info: Map<String, String>, stack: String? = null, withSystemLog: Boolean = true): File? = runCatching {
        if (!available || consent(context) == Consent.NO) return null
        val now = System.currentTimeMillis()
        val details = session + info
        val signature = ReportFile.signature(kind, stack, details)
        val prefs = prefs(context)
        val seen = readSeen(prefs.getString(SEEN, null))
        if (now - (seen[signature] ?: 0L) < REPEAT_MS) return null
        val today = now / 86_400_000L
        val (day, count) = prefs.getString(DAY, "0:0").orEmpty().split(':').let { (it.getOrNull(0)?.toLongOrNull() ?: 0L) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        val used = if (day == today) count else 0
        if (used >= PER_DAY) return null
        val input = ReportFile.Input(kind, now, appInfo(), deviceInfo(), details, stack, ring.snapshot(), if (withSystemLog && includeLogs(context)) systemLog() else emptyList(), if (includeLogs(context)) fileLogs() else emptyMap())
        val file = File(folder(context), "$now-$kind.zip")
        if (!ReportFile.write(input, includeLogs(context), secrets(), file)) return null
        seen[signature] = now
        prefs.edit().putString(SEEN, writeSeen(seen, now)).putString(DAY, "$today:${used + 1}").apply()
        trim(context)
        file
    }.getOrNull()

    /** What the app printed to the system log lately: Orion's own lines and those of the graphics layers it loads. */
    private fun systemLog(lines: Int = 500): List<String> = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", lines.toString()).redirectErrorStream(true).start()
        // logcat ends by itself; this is only for the day it does not
        Thread { runCatching { Thread.sleep(2500); process.destroy() } }.apply { isDaemon = true }.start()
        process.inputStream.bufferedReader().readLines().also { process.destroy() }
    }.getOrDefault(emptyList())

    private fun trim(context: Context) {
        val now = System.currentTimeMillis()
        val all = waiting(context)
        all.filter { now - (it.name.substringBefore('-').toLongOrNull() ?: now) > MAX_AGE_MS }.forEach { it.delete() }
        waiting(context).dropLast(MAX_WAITING).forEach { it.delete() }
    }

    private fun readSeen(text: String?): MutableMap<String, Long> = HashMap<String, Long>().also { map ->
        runCatching { JSONObject(text ?: "{}").let { json -> json.keys().forEach { map[it] = json.getLong(it) } } }
    }

    private fun writeSeen(map: Map<String, Long>, now: Long): String =
        JSONObject(map.filter { now - it.value < REPEAT_MS }.entries.sortedByDescending { it.value }.take(40).associate { it.key to it.value }).toString()

    private enum class Sent { Done, Later, Refused }

    /** Sends what waits, if the player has agreed. Blocks: call it off the main thread. Returns how many went. */
    @Synchronized
    fun sendWaiting(context: Context): Int {
        if (!available || consent(context) != Consent.YES) return 0
        var sent = 0
        for (file in waiting(context).take(5)) {
            when (upload(file)) {
                Sent.Done -> {
                    file.delete()
                    sent++
                    prefs(context).edit().putLong(SENT, System.currentTimeMillis()).apply()
                }
                Sent.Refused -> file.delete()
                Sent.Later -> return sent
            }
        }
        trim(context)
        return sent
    }

    private fun upload(file: File): Sent = try {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.setFixedLengthStreamingMode(file.length())
        // nothing here names the player or the phone: the report is the whole message
        connection.setRequestProperty("Content-Type", "application/zip")
        connection.setRequestProperty("User-Agent", "Orion")
        file.inputStream().use { input -> connection.outputStream.use { input.copyTo(it) } }
        val code = connection.responseCode
        connection.disconnect()
        when {
            code in 200..299 -> Sent.Done
            // too large, malformed or turned away: sending it again would only be the same
            code in 400..499 && code != 408 && code != 429 -> Sent.Refused
            else -> Sent.Later
        }
    } catch (e: java.io.IOException) {
        Sent.Later
    }

    /** Makes the first start of the process the place that sees how the last one ended, and catches Orion's own errors. */
    fun install(app: android.app.Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, "app-crash", mapOf("thread" to thread.name), error.stackTraceToString()) }
            previous?.uncaughtException(thread, error)
        }
        if (available) Thread { runCatching { lookAtEarlierEnds(app) } }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** The system keeps a short list of how Orion's earlier processes ended: a native crash or a hang leaves no handler a chance. */
    private fun lookAtEarlierEnds(context: Context) {
        if (Build.VERSION.SDK_INT < 30 || consent(context) == Consent.NO) return
        val prefs = prefs(context)
        val seen = prefs.getLong(EXITS, 0)
        val ends = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 6)
            .filter { it.timestamp > seen }.sortedBy { it.timestamp }
        for (end in ends) {
            val kind = when (end.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash"
                ApplicationExitInfo.REASON_ANR -> "not-answering"
                // killed for memory while it was what the player was using: the usual way an emulator dies on a phone
                ApplicationExitInfo.REASON_LOW_MEMORY -> if (end.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) "out-of-memory" else continue
                else -> continue
            }
            // what the system wrote about the end, and no memory dump: it can hold more than a report may carry
            record(context, kind, mapOf("status" to end.status.toString(), "description" to end.description.orEmpty(), "importance" to end.importance.toString()))
        }
        if (ends.isNotEmpty()) prefs.edit().putLong(EXITS, ends.last().timestamp).apply()
    }

    /**
     * A game's program ended. A normal exit is not a report. A program killed by a signal (status 128 and over) is,
     * and so is one that fails within half a minute of starting: it never really ran.
     */
    fun gameEnded(context: Context, status: Int, ranMs: Long, byPlayer: Boolean) {
        if (byPlayer || !available) return
        if (!(status >= 128 || (status != 0 && ranMs < 30_000))) return
        record(context, "game-ended", mapOf("status" to status.toString(), "ran" to "${ranMs / 1000} s"))
    }

    /** What a report holds, for the player to read before they agree or at any time after. */
    fun preview(file: File): List<Pair<String, Long>> = ReportFile.entries(file)

    fun summary(file: File): String = ReportFile.text(file, ReportFile.SUMMARY).orEmpty()
}

/** The last lines of what a game's programs printed. Lines come from several threads. */
class LineRing(private val size: Int) : Callback<String> {
    private val lines = ArrayDeque<String>()

    override fun call(line: String) {
        synchronized(this) {
            lines.addLast(if (line.length > 600) line.take(600) else line)
            if (lines.size > size) lines.removeFirst()
        }
    }

    fun snapshot(): List<String> = synchronized(this) { lines.toList() }

    fun clear() = synchronized(this) { lines.clear() }
}
