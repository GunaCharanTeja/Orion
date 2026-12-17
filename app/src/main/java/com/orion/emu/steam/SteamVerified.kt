package com.orion.emu.steam

import android.content.Context
import android.text.format.DateUtils

/**
 * The last time a game's files were checked, kept past a restart. It counts only for the build that was checked: an update or a change of
 * version makes the old result say nothing about the files that are there now, so it is not shown.
 */
object SteamVerified {
    class Check(val at: Long, val build: Long, val files: Int, val repaired: Int)

    private const val PREFS = "steam"
    private fun key(appId: Int) = "verified_$appId"

    fun save(context: Context, appId: Int, build: Long, files: Int, repaired: Int, now: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key(appId), "$now,$build,$files,$repaired").apply()
    }

    fun forget(context: Context, appId: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(key(appId)).apply()
    }

    /** The last check of the build that is installed now, or null when there is none or the game has changed since. */
    fun of(context: Context, appId: Int, installedBuild: Long?): Check? {
        val parts = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(appId), null)?.split(',') ?: return null
        if (parts.size != 4) return null
        val check = runCatching { Check(parts[0].toLong(), parts[1].toLong(), parts[2].toInt(), parts[3].toInt()) }.getOrNull() ?: return null
        return check.takeIf { installedBuild == null || it.build == installedBuild }
    }

    /** "Verified 3 days ago: all 1204 files are correct". */
    fun line(check: Check, now: Long = System.currentTimeMillis()): String {
        val ago = now - check.at
        val when_ = if (ago < DateUtils.MINUTE_IN_MILLIS) "just now" else DateUtils.getRelativeTimeSpanString(check.at, now, DateUtils.MINUTE_IN_MILLIS).toString().replaceFirstChar { it.lowercase() }
        return if (check.repaired == 0) "Verified $when_: all ${check.files} files are correct"
        else "Verified $when_: ${check.repaired} of ${check.files} files were put right"
    }
}
