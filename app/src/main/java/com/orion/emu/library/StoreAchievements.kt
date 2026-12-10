package com.orion.emu.library

import android.content.Context
import com.orion.emu.epic.EpicAchievements
import com.orion.emu.epic.EpicDownloads
import com.orion.emu.gog.GogAchievements

/** One achievement of a game of GOG or Epic. [unlockedAt] is null while locked, seconds since 1970 once unlocked (0 when the store gave no time). */
data class StoreAchievement(
    val key: String, val name: String, val description: String, val iconUnlocked: String, val iconLocked: String, val hidden: Boolean,
    val unlockedAt: Long?, val rarity: String,
) {
    val unlocked get() = unlockedAt != null
}

/** A store's achievements for one game: what the phone kept from the last time, and a fresh answer from the store. */
interface AchievementSource {
    /** The store's name as the screens say it. */
    val store: String

    fun known(): List<StoreAchievement>?

    fun refresh(): List<StoreAchievement>
}

object AchievementSources {
    fun of(context: Context, store: String, key: String): AchievementSource? = when (store) {
        Store.GOG -> GogAchievements(context, key)
        Store.EPIC -> EpicAchievements(context, key)
        else -> null
    }
}
