// When a game counts as ready for offline play follows BCD (thebcd69/bcd-games, MadeiraDock.swift, GPL-3.0).
package com.orion.emu.steam

import android.content.Context

/**
 * What is known about starting without a network. Whether such a start works is always decided by Valve's client; Orion
 * only remembers what the client said during starts with a network. Its offline sign-in belongs to the account, so one
 * such report covers every game, except one whose program Steam prepares for the account on its first start.
 */
class SteamOffline(context: Context) {

    enum class State { READY, NEEDS_FIRST_START, NEEDS_ONLINE }

    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("steam", Context.MODE_PRIVATE)

    private fun account(): Long? = SteamAccount(app).read()?.steamId?.let { it and 0xffffffffL }

    fun state(appId: Int): State {
        val account = account() ?: return State.NEEDS_ONLINE
        if (!preferences.getBoolean("offline_account_$account", false)) return State.NEEDS_ONLINE
        val prepared = SteamLibrary(app).record(appId)?.customFiles == true
        return if (prepared && !preferences.getBoolean("offline_app_$account.$appId", false)) State.NEEDS_FIRST_START else State.READY
    }

    /** Takes note of what the dock reported about the last start of [appId]. */
    fun observe(appId: Int, report: DockReport) {
        val account = account() ?: return
        val saved = "session-offline-requested" !in report.fields &&
            report.fields["session-requested-app-listed"] == 1L && report.fields["session-offline-ready"] == 1L
        if (saved) preferences.edit().putBoolean("offline_account_$account", true).putBoolean("offline_app_$account.$appId", true).apply()
    }
}
