package com.orion.emu.library

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.orion.emu.BuildConfig
import java.io.File
import java.io.IOException

/**
 * Newer versions of Orion itself. The signed manifest says what the newest one is; this decides whether this phone
 * is to be offered it, downloads it so that the file is checked before it is used, and hands it to Android's own
 * installer, which asks the player once. Nothing here is sent to a server beyond the plain request for the manifest.
 */
object AppUpdate {
    /** How long a check stands, so that opening the app often does not ask the servers often. */
    const val CHECK_EVERY_MS = 12L * 60 * 60 * 1000

    /**
     * The release to offer, or null. It must be newer than [current], run on this Android, not be withdrawn, be
     * rolled out to this phone's [bucket], and not need a newer system than the one installed ([baseLevel]).
     */
    fun pick(release: Release?, current: Int, sdk: Int, bucket: Int, baseLevel: Int): Release? = release?.takeIf {
        it.code > current && it.minSdk <= sdk && !it.withdrawn && bucket < it.rollout && it.needsBase <= baseLevel
    }

    /** Whether it is time to ask again: not within [CHECK_EVERY_MS] of the last time, unless the player asked. */
    fun due(lastCheck: Long, now: Long, forced: Boolean) = forced || lastCheck <= 0 || now - lastCheck >= CHECK_EVERY_MS || now < lastCheck

    private fun prefs(context: Context) = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)

    /** The version the player was last told about, so that a notice is shown once. */
    fun lastSeen(context: Context): Int = prefs(context).getInt("seen", BuildConfig.VERSION_CODE)

    fun markSeen(context: Context, code: Int) = prefs(context).edit().putInt("seen", code).apply()

    /** When the servers were last asked, in milliseconds; 0 when never. */
    fun lastChecked(context: Context): Long = prefs(context).getLong("checked", 0)

    /** What changed in the version that is running, to be shown once after an update. */
    class WhatsNew(val name: String, val changes: String)

    /**
     * Notes the version on a first run, so that a later update knows what it came from; and after an update says what
     * is new: the changelog that the app brings, or else what the release said when it was offered.
     */
    fun whatsNew(context: Context): WhatsNew? {
        val prefs = prefs(context)
        if (!prefs.contains("seen")) {
            markSeen(context, BuildConfig.VERSION_CODE)
            return null
        }
        if (prefs.getInt("seen", 0) >= BuildConfig.VERSION_CODE) return null
        val bundled = runCatching { context.assets.open("changelog.txt").bufferedReader().use { it.readText() } }.getOrNull()?.let { section(it, BuildConfig.VERSION_NAME) }
        val told = prefs.getString("pending_changes", "").orEmpty().takeIf { prefs.getString("pending_name", null) == BuildConfig.VERSION_NAME }
        return WhatsNew(BuildConfig.VERSION_NAME, (bundled ?: told).orEmpty())
    }

    /** The lines under "## [name]" in a changelog, or null when there is no such part. */
    fun section(text: String, name: String): String? {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trim() == "## $name" }
        if (start < 0) return null
        return lines.drop(start + 1).takeWhile { !it.startsWith("## ") }.joinToString("\n").trim().ifEmpty { null }
    }

    /** What an offered release said, kept so that the first start after installing it can show it. */
    private fun remember(context: Context, release: Release) {
        prefs(context).edit().putString("pending_name", release.name).putString("pending_changes", release.changes).apply()
    }

    /**
     * Asks the servers (or the kept list when [forced] is false and the last check is recent) whether a newer Orion
     * is on offer. Throws an [IOException] that can be shown when a forced check cannot reach them. Call off the main thread.
     */
    fun check(context: Context, baseLevel: Int, forced: Boolean = false): Release? {
        val now = System.currentTimeMillis()
        val manifest = if (due(prefs(context).getLong("checked", 0), now, forced)) {
            try {
                ManifestStore.refresh(context).also { prefs(context).edit().putLong("checked", now).apply() }
            } catch (e: IOException) {
                if (forced) throw e
                ManifestStore.cached(context)
            }
        } else ManifestStore.cached(context)
        return pick(manifest?.release, BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, ManifestStore.bucket(context), baseLevel)
    }

    private fun file(context: Context) = File(context.cacheDir, "update/orion.apk")

    /** Downloads the release; the file is kept only when it is the one the signed manifest describes. */
    fun download(context: Context, release: Release, progress: (Long, Long) -> Unit) {
        remember(context, release)
        val target = file(context)
        Downloader().fetch(Download(release.asset.urls, target, release.asset.size, release.asset.sha256, spare = release.asset.size), progress)
    }

    /** Whether Android lets Orion install packages; if not, [allowInstallingIntent] opens the page where the player allows it. */
    fun mayInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun allowInstallingIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Hands the downloaded file to Android's installer. The player confirms; the app restarts when it is done. */
    fun install(context: Context) {
        val apk = file(context)
        if (!apk.isFile) throw IOException("The update was not downloaded")
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input -> session.openWrite("orion.apk", 0, apk.length()).use { out -> input.copyTo(out); session.fsync(out) } }
            val done = PendingIntent.getBroadcast(
                context, id, Intent(context, Result::class.java).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(done.intentSender)
        }
    }

    /** Android's answer: when it needs the player's say, the page that asks is opened. */
    class Result : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                @Suppress("DEPRECATION")
                val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
