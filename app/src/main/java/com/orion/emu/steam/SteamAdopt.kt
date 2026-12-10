package com.orion.emu.steam

import android.content.Context
import android.os.Environment
import android.util.Log
import com.orion.emu.library.GameLibrary
import java.io.File

/**
 * Finds games that Orion once installed from Steam and that are still on the phone, though Orion has forgotten them: a
 * reinstalled Orion keeps no records, but the files in the games' folders outside its storage stay, together with the
 * note that says which version of each depot they are. Such a game is taken up again as installed, so it gets Steam's
 * saves and updates back, and an update fetches only what has changed.
 */
class SteamAdopt(context: Context) {

    private val app = context.applicationContext
    private val library = SteamLibrary(app)

    /** A game on the phone that an owned game of the account matches. */
    data class Found(val game: SteamApp, val folder: File, val depots: List<InstalledDepot>, val upToDate: Boolean)

    /** The folders that hold games Orion fetched, beyond its own storage. */
    private fun bases(): List<File> {
        @Suppress("DEPRECATION")
        val phone = Environment.getExternalStorageDirectory()
        val cards = File("/storage").listFiles()?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" && it.canRead() }.orEmpty()
        return (listOfNotNull(library.base?.let(::File)) + (listOf(phone) + cards).map { File(it, "OrionGames/Steam") })
            .filter { it.isDirectory }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.path) }
    }

    /** What is on the phone that the account owns and that is not installed as far as Orion knows. */
    fun scan(): List<Found> {
        val owned = library.cached()
        if (owned.isEmpty()) return emptyList()
        val known = library.installed().values.mapTo(HashSet()) { it.installDir }
        val found = ArrayList<Found>()
        for (base in bases()) for (folder in base.listFiles().orEmpty()) {
            if (!folder.isDirectory || folder.name in known) continue
            val note = readNote(File(folder, "$CONFIG/$NOTE"))
            found.add(match(owned, folder, note) ?: continue)
        }
        return found.distinctBy { it.game.id }
    }

    /** Takes each found game up again as installed; the names of those that were. Not for the main thread. */
    suspend fun adoptAll(): List<String> {
        val steamId = SteamSession.get(app).account.read()?.steamId ?: return emptyList()
        val taken = ArrayList<String>()
        for (one in scan()) {
            try {
                adopt(one, steamId)
                taken.add(one.game.name)
            } catch (e: Exception) {
                Log.w(TAG, "${one.game.name} could not be taken up", e)
            }
        }
        return taken
    }

    private suspend fun adopt(found: Found, steamId: Long) {
        val game = found.game
        val name = found.folder.name
        library.place(name, found.folder.parentFile?.path)
        val shared = found.depots.mapNotNull { depot -> game.depots.firstOrNull { it.id == depot.id }?.fromApp?.let { depot.id to it } }
        library.writeRecord(
            game.id,
            SteamData.manifest(
                game.id, game.name, name,
                // a game that is not known to be the newest build says so, which has Orion offer the update
                if (found.upToDate) game.buildId else 0L,
                steamId, found.depots, shared = shared, language = LANGUAGE,
            ),
        )
        SteamPlay(app).addToLibrary(GameLibrary(app), game)
    }

    companion object {
        private const val TAG = "SteamAdopt"
        private const val CONFIG = ".DepotDownloader"
        private const val NOTE = "orion-installed"
        private const val LANGUAGE = "english"

        /** The depots a note lists and the manifest each was fetched at; empty when there is no such note. */
        fun readNote(note: File): Map<Int, Long> = if (!note.isFile) emptyMap() else note.readLines().mapNotNull { line ->
            val parts = line.trim().split(' ')
            val depot = parts.getOrNull(0)?.toIntOrNull()
            val manifest = parts.getOrNull(1)?.toLongOrNull()
            if (depot == null || manifest == null) null else depot to manifest
        }.toMap()

        /**
         * The owned game that the folder holds: one whose folder name is the same to the letter, and that has at least
         * one of the depots the note lists.
         */
        fun match(owned: List<SteamApp>, folder: File, note: Map<Int, Long>): Found? {
            if (note.isEmpty()) return null
            val game = owned.firstOrNull { it.installFolder() == folder.name && it.depots.any { depot -> depot.id in note } } ?: return null
            val depots = game.depots.filter { it.id in note }.distinctBy { it.id }
                .map { InstalledDepot(it.id, note.getValue(it.id), it.diskBytes, it.dlc) }
            // every depot the note lists is at the manifest Steam now names for it
            val current = game.depots.filter { it.id in note && it.manifest != 0L }.all { it.manifest == note[it.id] }
            return Found(game, folder, depots, current)
        }
    }
}
