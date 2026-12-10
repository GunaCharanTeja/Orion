package com.orion.emu.saves

import android.content.Context
import android.os.Environment
import com.orion.emu.library.DosPaths
import com.orion.emu.library.Game
import com.orion.emu.library.GameFiles
import com.orion.emu.library.GameLibrary
import com.orion.emu.steam.SteamCloudSaves
import com.orion.emu.xenvironment.ImageFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What is backed up of one game. [folder] names the game's folder among the backups. */
data class SaveChoice(val folder: String, val places: List<SavePlace>, val automatic: Boolean)

data class Backup(val file: File, val manifest: Manifest)

/** The save backups of every game, whichever way it came into the library. */
class SaveBackups(context: Context) {

    private val app = context.applicationContext
    private val own = File(app.filesDir, "saves")
    private val preferences = app.getSharedPreferences("saves", Context.MODE_PRIVATE)

    /** A folder of the phone chosen for new backups; null keeps them in Orion's storage, where they go when Orion goes. */
    var phoneFolder: String?
        get() = preferences.getString(KEY_FOLDER, null)
        set(value) = preferences.edit().putString(KEY_FOLDER, value).apply()

    private fun roots(): List<File> = listOfNotNull(phoneFolder?.let(::File), File(own, "backups"))

    private fun choiceFile(game: Game) = File(own, "games/${game.id}.json")

    fun choice(game: Game): SaveChoice {
        val file = choiceFile(game)
        runCatching {
            val j = JSONObject(file.readText())
            val places = j.getJSONArray("places")
            return SaveChoice(j.getString("folder"), (0 until places.length()).map {
                val p = places.getJSONObject(it)
                SavePlace(Anchor.valueOf(p.getString("anchor")), p.getString("path"))
            }, j.optBoolean("automatic"))
        }
        // a game that was taken out of the library and added again finds its backups, and what they held, by its name
        val folder = DosPaths.fileName(game.name)
        val before = list(folder).firstOrNull { it.manifest.kind != BackupKind.SAFETY }
        return SaveChoice(folder, before?.manifest?.held?.map { it.place }.orEmpty(), false)
    }

    fun keep(game: Game, choice: SaveChoice) {
        val file = choiceFile(game)
        file.parentFile?.mkdirs()
        val part = File(file.path + ".part")
        part.writeText(
            JSONObject().put("folder", choice.folder).put("automatic", choice.automatic)
                .put("places", JSONArray(choice.places.map { JSONObject().put("anchor", it.anchor.name).put("path", it.path) }))
                .toString(),
        )
        if (!part.renameTo(file)) {
            file.delete()
            part.renameTo(file)
        }
    }

    fun bases(game: Game): SaveBases? {
        val home = GameLibrary(app).containerHome(game.containerId) ?: return null
        val drive = File(home, ".wine/drive_c")
        // a program lying loose in Download has no folder of its own to look into
        @Suppress("DEPRECATION")
        val storage = listOf(Environment.getExternalStorageDirectory(), app.filesDir) +
            File("/storage").listFiles().orEmpty().filter { it.name != "emulated" && it.name != "self" }
        val folder = game.program?.let(GameFiles::gameFolder)?.takeIf { GameFiles.refusal(it, storage, emptyList(), emptyList()) == null }
        return SaveBases(File(drive, "users/${ImageFs.USER}"), folder, drive)
    }

    private fun list(folder: String): List<Backup> = roots().flatMap { File(it, folder).listFiles().orEmpty().toList() }
        .filter { it.isFile && it.name.endsWith(".zip") }
        .mapNotNull { file -> SaveArchive.read(file)?.let { Backup(file, it) } }
        .sortedByDescending { it.manifest.taken }

    /** Newest first. */
    fun list(game: Game): List<Backup> = list(choice(game).folder)

    fun backUp(game: Game, kind: BackupKind, places: List<SavePlace>? = null): Backup {
        val choice = choice(game)
        val wanted = places ?: choice.places
        if (wanted.isEmpty()) throw IOException("Choose what to back up first.")
        val bases = bases(game) ?: throw IOException("This game's container is missing.")
        val root = phoneFolder?.let(::File)
        if (root != null && !root.isDirectory) throw IOException("The backup folder on the phone is not there. Choose it again.")
        val folder = File(root ?: File(own, "backups"), choice.folder)
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(now))
        val target = generateSequence(1) { it + 1 }
            .map { File(folder, "$stamp ${kind.name.lowercase()}${if (it == 1) "" else " $it"}.zip") }.first { !it.exists() }
        val manifest = SaveArchive.write(target, game.name, kind, now, wanted, bases)
        if (places == null) keep(game, choice)
        prune(choice.folder, kind)
        return Backup(target, manifest)
    }

    /** What is there now is backed up before the old files go over it. */
    fun restore(game: Game, backup: Backup, exactly: Boolean): Int {
        val bases = bases(game) ?: throw IOException("This game's container is missing.")
        val places = backup.manifest.held.map { it.place }
        // an empty or missing folder has nothing to keep; one too big to measure makes the backup say why
        if (places.any { place -> bases.file(place)?.let(SaveArchive::measure)?.files != 0 && bases.file(place) != null }) {
            backUp(game, BackupKind.SAFETY, places)
        }
        return SaveArchive.restore(backup.file, bases, exactly)
    }

    fun delete(backup: Backup) {
        if (backup.file.exists() && !backup.file.delete()) throw IOException("The backup could not be deleted.")
    }

    /** What was written since the game was last started, apart from what is backed up already. */
    fun found(game: Game): List<Found> {
        val bases = bases(game) ?: return emptyList()
        val steam = game.steamApp?.let { appId ->
            GameLibrary(app).containerHome(game.containerId)?.let { SteamCloudSaves(app, appId, it).localFolder() }
        }
        // the start is written down a moment before Windows begins, and files carry whole seconds
        return SaveFinder.changed(game.info.lastPlayed - 2_000, bases, listOfNotNull(steam), choice(game).places)
    }

    /** After a game: backs up by itself where that was asked for and something has changed since the last backup. */
    fun afterPlay(game: Game): Boolean {
        val choice = choice(game)
        if (!choice.automatic || choice.places.isEmpty()) return false
        val bases = bases(game) ?: return false
        val last = list(choice.folder).firstOrNull { it.manifest.kind != BackupKind.SAFETY }?.manifest
        val changed = last == null || choice.places.any { place ->
            val tally = bases.file(place)?.let(SaveArchive::measure)
            tally != null && tally.files > 0 && (tally.newest > last.taken || last.held.none { it.place.key == place.key })
        }
        if (!changed) return false
        backUp(game, BackupKind.AUTO)
        return true
    }

    /** Backups made without being asked do not pile up for ever; the ones made by hand are never removed. */
    private fun prune(folder: String, kind: BackupKind) {
        val most = when (kind) {
            BackupKind.MANUAL -> return
            BackupKind.AUTO -> 10
            BackupKind.SAFETY -> 5
        }
        list(folder).filter { it.manifest.kind == kind }.drop(most).forEach { it.file.delete() }
    }

    private companion object {
        const val KEY_FOLDER = "phone_folder"
    }
}
