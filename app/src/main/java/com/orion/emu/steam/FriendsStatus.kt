package com.orion.emu.steam

import android.content.Context

/**
 * How the account shows itself to friends while a Steam game runs. Off, the default, leaves Steam's friends out of the
 * start altogether: the account is announced to nobody and no list is read.
 */
enum class FriendsStatus(val persona: Int, val title: String, val about: String) {
    OFF(0, "Off", "No friends list, and nothing is announced"),
    ONLINE(1, "Online", "Friends see you playing"),
    AWAY(3, "Away", "Friends see you as away"),
    INVISIBLE(7, "Invisible", "You see friends; they see you offline");

    companion object {
        private const val KEY = "friends_status"

        private fun preferences(context: Context) = context.getSharedPreferences("steam", Context.MODE_PRIVATE)

        fun chosen(context: Context): FriendsStatus = preferences(context).getInt(KEY, 0).let { saved -> entries.firstOrNull { it.persona == saved } ?: OFF }

        fun choose(context: Context, status: FriendsStatus) = preferences(context).edit().putInt(KEY, status.persona).apply()
    }
}
