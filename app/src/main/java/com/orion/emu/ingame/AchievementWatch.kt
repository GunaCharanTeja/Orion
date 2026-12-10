package com.orion.emu.ingame

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.orion.emu.steam.Achievement
import com.orion.emu.steam.SteamAchievements

/**
 * Says when an achievement unlocks while a Steam game runs, from the record Valve's client keeps on the phone: no
 * network and no connection of Orion's own is needed beside the game's.
 */
class AchievementWatch(context: Context, private val appId: Int, private val unlocked: (Achievement, Bitmap?) -> Unit) {

    private val achievements = SteamAchievements(context)
    private val thread = HandlerThread("OrionAchievements", android.os.Process.THREAD_PRIORITY_BACKGROUND)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var handler: Handler
    private val started = System.currentTimeMillis() / 1000
    private var stamp = 0L
    private var said: Set<Any>? = null
    @Volatile private var stopped = false
    private var pictures: Thread? = null

    private val look = object : Runnable {
        override fun run() {
            runCatching {
                if (pictures == null) gatherPictures()
                compare()
            }.onFailure { Log.w(TAG, "The achievements could not be read", it) }
            handler.postDelayed(this, EVERY_MS)
        }
    }

    /** The pictures of what can still unlock are brought onto the phone ahead of time, one after another. */
    private fun gatherPictures() {
        val locked = achievements.known(appId)?.filter { !it.unlocked } ?: return
        pictures = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            var missed = 0
            for (one in locked) {
                // without a network every fetch waits in vain: a few are enough to know
                if (stopped || missed >= GIVE_UP) break
                if (achievements.fetchPicture(appId, one.icon) == null) missed++ else missed = 0
            }
        }.apply { name = "OrionAchievementPictures"; start() }
    }

    private fun compare() {
        val record = achievements.record(appId) ?: return
        val now = record.lastModified() * 31 + record.length()
        if (said != null && now == stamp) return
        stamp = now
        val list = achievements.known(appId)
        val open = list.orEmpty().filter { it.unlocked }
        val before = said
        said = open.mapTo(HashSet<Any>()) { it.slot }.apply { before?.let(::addAll) }
        if (before == null) return
        // the client fetches older unlocks as it starts; only ones of this session are news
        for (fresh in open) if (fresh.slot !in before && (fresh.unlockedAt ?: 0L) >= started - SLACK_S) {
            // decoded here, so that the word of it appears whole
            val picture = achievements.fetchPicture(appId, fresh.icon)?.let { BitmapFactory.decodeFile(it.path) }
            main.post { unlocked(fresh, picture) }
        }
    }

    fun start() {
        thread.start()
        handler = Handler(thread.looper)
        handler.post(look)
    }

    fun stop() {
        stopped = true
        if (thread.isAlive) thread.quitSafely()
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val TAG = "AchievementWatch"
        const val EVERY_MS = 2000L
        const val SLACK_S = 120L
        const val GIVE_UP = 3
    }
}
