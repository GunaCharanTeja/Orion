package com.orion.emu.saves

import android.content.Context
import android.os.Build
import android.os.Environment
import com.orion.emu.library.DosPaths
import com.orion.emu.library.Game
import com.orion.emu.library.GameFiles
import com.orion.emu.library.GameLibrary
import com.orion.emu.library.StorageVolumes
import com.orion.emu.steam.SteamCloudSaves
import com.orion.emu.xenvironment.ImageFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What is backed up of one game. [folder] names the game's folder among the backups. */
data class SaveChoice(val folder: String, val places: List<SavePlace>, val automatic: Boolean)

/** [onPhone] says whether the second copy, on the phone's storage, was made, and [phoneProblem] why not when it was wanted. */
data class Backup(val file: File, val manifest: Manifest, val onPhone: Boolean = false, val phoneProblem: String? = null)

/** The save backups of every game, whichever way it came into the library. */
class SaveBackups(context: Context) {

    private val app = context.applicationContext
    private val own = File(app.filesDir, "saves")
    private val preferences = app.getSharedPreferences("saves", Context.MODE_PRIVATE)

    /** A folder of the phone chosen for the second copy; null is the usual one, "Orion" in the phone's storage. */
    var phoneFolder: String?
        get() = preferences.getString(KEY_FOLDER, null)
        set(value) = preferences.edit().putString(KEY_FOLDER, value).apply()

    /** Whether a second copy goes to the phone's storage, which stays when Orion is removed. On unless the player turned it off. */
    var phoneCopy: Boolean
        get() = preferences.getBoolean(KEY_COPY, true)
        set(value) = preferences.edit().putBoolean(KEY_COPY, value).apply()

    private val ownRoot get() = File(own, "backups")

    /** Where the second copy goes, or null when there is none to make or Orion may not use the phone's storage. */
    fun phoneRoot(): File? {
        if (!phoneCopy) return null
        phoneFolder?.let { return File(it) }
        val allowed = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else app.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        @Suppress("DEPRECATION")
        return if (allowed) File(Environment.getExternalStorageDirectory(), "Orion/Save backups") else null
    }

    private fun roots(): List<File> = listOfNotNull(ownRoot, phoneRoot())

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
        val storage = StorageVolumes.allRoots(app) + app.filesDir
        val folder = game.program?.let(GameFiles::gameFolder)?.takeIf { GameFiles.refusal(it, storage, emptyList(), emptyList()) == null }
        return SaveBases(File(drive, "users/${ImageFs.USER}"), folder, drive)
    }

    // a backup held in both places is one backup: Orion's copy is the one that is read
    private fun list(folder: String): List<Backup> = roots().flatMap { File(it, folder).listFiles().orEmpty().toList() }
        .filter { it.isFile && it.name.endsWith(".zip") }
        .distinctBy { it.name }
        .mapNotNull { file -> SaveArchive.read(file)?.let { Backup(file, it) } }
        .sortedByDescending { it.manifest.taken }

    /** Newest first. */
    fun list(game: Game): List<Backup> = list(choice(game).folder)

    fun backUp(game: Game, kind: BackupKind, places: List<SavePlace>? = null): Backup {
        val choice = choice(game)
        val wanted = places ?: choice.places
        if (wanted.isEmpty()) throw IOException("Choose what to back up first.")
        val bases = bases(game) ?: throw IOException("This game's container is missing.")
        val folder = File(ownRoot, choice.folder)
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(now))
        val target = generateSequence(1) { it + 1 }
            .map { File(folder, "$stamp ${kind.name.lowercase()}${if (it == 1) "" else " $it"}.zip") }
            .first { name -> roots().none { File(it, "${choice.folder}/${name.name}").exists() } }
        val manifest = SaveArchive.write(target, game.name, kind, now, wanted, bases)
        if (places == null) keep(game, choice)
        val copy = mirror(target, choice.folder)
        prune(choice.folder, kind)
        return Backup(target, manifest, copy.first, copy.second)
    }

    /** Puts [file] in the other place too, as far as that is wanted and allowed: whether it is there, and why not. */
    private fun mirror(file: File, folder: String): Pair<Boolean, String?> {
        if (!phoneCopy) return false to null
        val root = phoneRoot() ?: return false to "Orion may not use the phone's storage yet."
        return try {
            val target = File(root, "$folder/${file.name}")
            if (!target.exists()) {
                val dir = target.parentFile
                if (dir != null && !dir.isDirectory && !dir.mkdirs()) throw IOException("The folder ${dir.path} cannot be made.")
                val part = File(target.path + ".part")
                try {
                    file.copyTo(part, overwrite = true)
                    if (!part.renameTo(target)) throw IOException("The copy cannot be finished.")
                } finally {
                    part.delete()
                }
            }
            true to null
        } catch (e: IOException) {
            false to (e.message ?: "The copy failed.")
        }
    }

    /** After a reinstall Orion's own copies are gone and the phone's are there, or the phone's were not allowed yet: each place gets what the other has. */
    fun sync(game: Game) {
        val folder = choice(game).folder
        val own = File(ownRoot, folder)
        for (backup in list(folder)) {
            if (!File(own, backup.file.name).exists()) {
                runCatching {
                    own.mkdirs()
                    val part = File(own, backup.file.name + ".part")
                    try {
                        backup.file.copyTo(part, overwrite = true)
                        part.renameTo(File(own, backup.file.name))
                    } finally {
                        part.delete()
                    }
                }
            } else mirror(File(own, backup.file.name), folder)
        }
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

    /**
     * Adds a backup that was made elsewhere, on another phone or before a reinstall, among this game's. A file that is no
     * backup of Orion's is refused. A game with nothing chosen yet takes the places the backup holds, so that it can be backed up again.
     */
    fun import(game: Game, source: InputStream): Backup {
        val choice = choice(game)
        val folder = File(ownRoot, choice.folder)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The backup folder cannot be made.")
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date())
        val target = generateSequence(1) { it + 1 }.map { File(folder, "$stamp imported${if (it == 1) "" else " $it"}.zip") }
            .first { name -> roots().none { File(it, "${choice.folder}/${name.name}").exists() } }
        val part = File(folder, target.name + ".part")
        try {
            part.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    total += read
                    // a save backup is small; a file this big was picked by mistake
                    if (total > MOST_IMPORTED) throw IOException("That file is too big to be a save backup.")
                    out.write(buffer, 0, read)
                }
            }
            val manifest = SaveArchive.read(part) ?: throw IOException("That file is not a save backup made by Orion.")
            if (!part.renameTo(target)) throw IOException("The backup could not be added.")
            if (choice.places.isEmpty()) keep(game, choice.copy(places = manifest.held.map { it.place }))
            val copy = mirror(target, choice.folder)
            return Backup(target, manifest, copy.first, copy.second)
        } finally {
            part.delete()
        }
    }

    /** Writes a backup's file where the player chose, to keep it or to take it to another phone. */
    fun export(backup: Backup, out: OutputStream) {
        backup.file.inputStream().use { it.copyTo(out) }
    }

    /** Every copy of it, in Orion's storage and on the phone. */
    fun delete(backup: Backup) {
        val folder = backup.file.parentFile?.name.orEmpty()
        val copies = (roots().map { File(it, "$folder/${backup.file.name}") } + backup.file).distinct()
        if (copies.any { it.exists() && !it.delete() }) throw IOException("The backup could not be deleted.")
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
        list(folder).filter { it.manifest.kind == kind }.drop(most).forEach { runCatching { delete(it) } }
    }

    private companion object {
        const val KEY_FOLDER = "phone_folder"
        const val KEY_COPY = "phone_copy"
        const val MOST_IMPORTED = 2L shl 30
    }
}
