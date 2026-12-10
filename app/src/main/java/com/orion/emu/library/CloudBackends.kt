package com.orion.emu.library

import android.content.Context
import com.orion.emu.epic.EpicCloudSaves
import com.orion.emu.epic.EpicDownloads
import com.orion.emu.gog.GogCloudSaves
import com.orion.emu.gog.GogDownloads
import com.orion.emu.steam.SteamCloudSaves
import java.io.File

/** The cloud of a store for one game: [key] is the Steam app id or the GOG product id, [home] the game's container. */
object CloudBackends {
    fun of(context: Context, store: String, key: String, home: File): CloudBackend? = when (store) {
        Store.STEAM -> key.toIntOrNull()?.let { SteamCloudSaves(context, it, home) }
        Store.GOG -> GogCloudSaves(context, key, GogDownloads.installs(context).value[key]?.path?.let(::File), home)
        Store.EPIC -> EpicCloudSaves(context, key, EpicDownloads.installs(context).value[key]?.path?.let(::File), home)
        else -> null
    }

    /** The store and key a game's cloud answers to, or null for a game that has none. */
    fun keyOf(context: Context, game: Game): Pair<String, String>? = when {
        game.steamApp != null -> Store.STEAM to game.steamApp.toString()
        game.store == Store.GOG -> GogCloudSaves.installOf(context, game.program)?.let { Store.GOG to it.product }
        game.store == Store.EPIC -> EpicCloudSaves.installOf(context, game.program)?.let { Store.EPIC to it.app }
        else -> null
    }
}
