package com.orion.emu.library

import android.content.Context
import android.util.Log
import com.orion.emu.container.ContainerManager
import com.orion.emu.steam.SafeFiles
import com.orion.emu.steam.SteamClientFiles
import com.orion.emu.steam.SteamDownloads
import com.orion.emu.steam.SteamLibrary
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Where a game's files are, as its container sees them. */
enum class GamePlace { UNKNOWN, OUTSIDE, ON_C, MOVED_TO_C }

sealed interface MovePlan {
    data class Ready(
        val gameId: String,
        val name: String,
        val from: File,
        val to: File,
        val files: Int,
        val bytes: Long,
        val free: Long,
        /** Out of drive C again, to where the game came from. */
        val back: Boolean,
        val steam: Int?,
    ) : MovePlan {
        val fits get() = free - SPARE >= bytes
    }

    data class Refused(val why: String) : MovePlan

    companion object {
        /** Left free on the storage a game is moved to. */
        const val SPARE = 500L * 1024 * 1024
    }
}

/**
 * Moves a game's files into drive C of its container, and back. The files are copied and checked first, then the game
 * is switched over, and only then is the old copy deleted, so that the game is whole in one place at every moment. What
 * was under way is written down, for [tidy] to finish or undo should the app be stopped half way.
 *
 * A Steam game is on drive C when it lies in Orion's own storage: every container reaches Valve's folder there through
 * a link in its Program Files.
 */
class DriveC(context: Context) {

    private val app = context.applicationContext
    private val library = GameLibrary(app)
    private val steam by lazy { SteamLibrary(app) }
    private val journal = File(app.filesDir, "drive-move.json")

    private fun driveOf(containerId: Int): File? = library.containerHome(containerId)?.let { File(it, ".wine/drive_c") }

    private fun under(file: File, folder: File) = file.path == folder.path || file.path.startsWith(folder.path.trimEnd('/') + "/")

    fun place(game: Game): GamePlace {
        val program = game.program ?: return GamePlace.UNKNOWN
        val drive = driveOf(game.containerId) ?: return GamePlace.UNKNOWN
        val real = program.canonicalFile
        val here = under(real, drive.canonicalFile) || (game.steamApp != null && under(real, SteamClientFiles(app).root.canonicalFile))
        if (!here) return GamePlace.OUTSIDE
        return if (library.store.read(game.id).cameFrom != null) GamePlace.MOVED_TO_C else GamePlace.ON_C
    }

    /** What moving this game would do: onto drive C, or, for one that was moved there, back. Walks the folder. */
    fun plan(game: Game): MovePlan = when (place(game)) {
        GamePlace.UNKNOWN -> MovePlan.Refused("Orion cannot find the game's program.")
        GamePlace.ON_C -> MovePlan.Refused("The game is on drive C already.")
        GamePlace.OUTSIDE -> if (game.steamApp != null) steamIn(game, game.steamApp) else moveIn(game)
        GamePlace.MOVED_TO_C -> if (game.steamApp != null) steamBack(game, game.steamApp) else moveBack(game)
    }

    private fun ready(game: Game, from: File, to: File, back: Boolean): MovePlan {
        val (files, bytes) = GameFiles.measure(from)
        val room = generateSequence(to.absoluteFile) { it.parentFile }.firstOrNull { it.isDirectory }?.usableSpace ?: 0L
        return MovePlan.Ready(game.id, game.name, from, to, files, bytes, room, back, game.steamApp)
    }

    private fun others(game: Game) = library.games().filter { it.id != game.id }.mapNotNull { it.program?.absoluteFile }

    private fun moveIn(game: Game): MovePlan {
        val program = game.program!!.absoluteFile
        val folder = FolderCopy.wholeFolder(program) ?: return MovePlan.Refused("The program has no folder of its own.")
        if (SafeFiles.isLink(folder)) return MovePlan.Refused("The game's folder is a link.")
        val drives = ContainerManager(app).containers.flatMap { DosPaths.parse(it.drives) }
            .map { it.target }.filter { it.isNotEmpty() }.map(::File)
        GameFiles.refusal(folder, library.storageRoots(), drives, others(game))?.let {
            return MovePlan.Refused("$it Give the game a folder of its own first.")
        }
        if (!library.canRetarget(game)) return MovePlan.Refused("Orion cannot rewrite this game's shortcut.")
        val games = File(driveOf(game.containerId)!!, GAMES)
        return ready(game, folder, File(games, DosPaths.unusedName(folder.name) { File(games, it).exists() }), back = false)
    }

    private fun moveBack(game: Game): MovePlan {
        val program = game.program!!.absoluteFile
        val games = File(driveOf(game.containerId)!!, GAMES)
        if (!under(program, games.absoluteFile)) return MovePlan.Refused("The game is no longer where Orion put it.")
        val folder = File(games, program.relativeTo(games.absoluteFile).path.substringBefore('/'))
        val to = File(library.store.read(game.id).cameFrom!!)
        if (taken(to)) return MovePlan.Refused("There is already something at ${to.path}.")
        if (others(game).any { under(it, folder.absoluteFile) }) return MovePlan.Refused("Another game in your library starts from this folder.")
        if (!library.canRetarget(game)) return MovePlan.Refused("Orion cannot rewrite this game's shortcut.")
        return ready(game, folder, to, back = true)
    }

    private fun busy(appId: Int) =
        if (SteamDownloads.state.value[appId]?.unfinished == true) MovePlan.Refused("Let its download finish, or cancel it, first.") else null

    private fun steamIn(game: Game, appId: Int): MovePlan {
        val record = steam.record(appId)?.takeIf { it.finished } ?: return MovePlan.Refused("Finish installing the game first.")
        busy(appId)?.let { return it }
        val real = steam.elsewhere(record.installDir) ?: return MovePlan.Refused("The game is not in a folder Orion put it in.")
        if (!real.isDirectory) return MovePlan.Refused("The storage that holds this game is not there.")
        if (!real.name.equals(record.installDir, true)) return MovePlan.Refused("The game's folder does not carry its name.")
        if (others(game).any { under(it, real) }) return MovePlan.Refused("Another game in your library starts from this folder.")
        return ready(game, real, steam.folder(record.installDir), back = false)
    }

    private fun steamBack(game: Game, appId: Int): MovePlan {
        val record = steam.record(appId)?.takeIf { it.finished } ?: return MovePlan.Refused("Finish installing the game first.")
        busy(appId)?.let { return it }
        val at = steam.folder(record.installDir)
        if (SafeFiles.isLink(at) || !at.isDirectory) return MovePlan.Refused("The game is no longer where Orion put it.")
        val to = File(library.store.read(game.id).cameFrom!!)
        if (taken(to)) return MovePlan.Refused("There is already something at ${to.path}.")
        return ready(game, at, to, back = true)
    }

    private fun taken(folder: File) = folder.exists() && !(folder.isDirectory && folder.list()?.isEmpty() == true)

    /**
     * Carries a plan out. [switching] is told when the copy is complete and stopping is no longer possible. Returns
     * words about old files that could not be deleted, or null.
     */
    fun carryOut(plan: MovePlan.Ready, copied: (Long) -> Unit, check: () -> Unit, switching: () -> Unit): String? {
        val game = library.games().firstOrNull { it.id == plan.gameId } ?: throw IOException("The game is no longer in the library")
        val now = plan(game)
        if (now !is MovePlan.Ready || now.from != plan.from) throw IOException((now as? MovePlan.Refused)?.why ?: "The game has changed meanwhile")
        val to = now.to
        if (!now.fits) throw IOException("There is not enough room")
        val parent = to.absoluteFile.parentFile!!
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Orion cannot write to ${parent.path}")
        val staging = File(parent, STAGING + to.name)
        SafeFiles.delete(staging)
        write(now, staging, to)
        try {
            FolderCopy.copy(now.from, staging, copied, check)
            switching()
            val leftover = if (now.steam != null) switchSteam(now, staging, to) else switchOwn(game, now, staging, to)
            return try {
                SafeFiles.delete(leftover)
                journal.delete()
                null
            } catch (e: IOException) {
                Log.w(TAG, "Old files stayed at $leftover", e)
                journal.delete()
                "Some old files could not be deleted: ${leftover.path}"
            }
        } catch (e: Throwable) {
            runCatching { SafeFiles.delete(staging) }
            journal.delete()
            throw e
        }
    }

    /** A game of one's own: the folder takes its place and the shortcut is pointed at it. Returns what is now to go. */
    private fun switchOwn(game: Game, plan: MovePlan.Ready, staging: File, to: File): File {
        val relative = game.program!!.absoluteFile.relativeTo(plan.from.absoluteFile).path
        if (to.isDirectory) to.delete()
        if (!staging.renameTo(to)) throw IOException("The copy could not be put in place")
        try {
            val program = FolderCopy.spelt(to, relative)
            if (!program.isFile) throw IOException("The program did not arrive")
            library.retarget(game, program, cameFrom = if (plan.back) null else plan.from.path)
        } catch (e: Throwable) {
            runCatching { SafeFiles.delete(to) }
            throw e
        }
        return plan.from
    }

    /** A Steam game keeps its place beside Valve's client: a folder of Orion's own there, or a link to one outside. */
    private fun switchSteam(plan: MovePlan.Ready, staging: File, to: File): File {
        val at = if (plan.back) plan.from else to
        val aside = File(at.parentFile, ASIDE + at.name)
        SafeFiles.delete(aside)
        if (plan.back) {
            if (to.isDirectory) to.delete()
            if (!staging.renameTo(to)) throw IOException("The copy could not be put in place")
        }
        if (!at.renameTo(aside)) throw IOException("The game's old place could not be set aside")
        try {
            if (plan.back) Files.createSymbolicLink(at.toPath(), to.toPath())
            else if (!staging.renameTo(at)) throw IOException("The copy could not be put in place")
        } catch (e: Throwable) {
            aside.renameTo(at)
            if (plan.back) runCatching { SafeFiles.delete(to) }
            throw e
        }
        library.store.update(plan.gameId) { it.copy(cameFrom = if (plan.back) null else plan.from.path) }
        if (plan.back) return aside
        SafeFiles.delete(aside) // only the link
        return plan.from
    }

    private fun write(plan: MovePlan.Ready, staging: File, to: File) {
        journal.writeText(
            JSONObject().put("game", plan.gameId).put("steam", plan.steam != null).put("back", plan.back)
                .put("from", plan.from.path).put("to", to.path).put("staging", staging.path).toString(),
        )
    }

    /** Finishes or undoes a move the app was stopped in, going by what the files say happened. */
    fun tidy() {
        val j = runCatching { JSONObject(journal.readText()) }.getOrNull() ?: return
        runCatching {
            val from = File(j.getString("from"))
            val to = File(j.getString("to"))
            val staging = File(j.getString("staging"))
            if (j.getBoolean("steam")) tidySteam(j.getString("game"), j.getBoolean("back"), from, to)
            else tidyOwn(j.getString("game"), j.getBoolean("back"), from, to)
            if (staging.name.startsWith(STAGING)) SafeFiles.delete(staging)
        }.onFailure { Log.w(TAG, "A move that was cut off could not be tidied up", it) }
        journal.delete()
    }

    private fun tidySteam(gameId: String, back: Boolean, from: File, to: File) {
        val at = if (back) from else to
        val aside = File(at.parentFile, ASIDE + at.name)
        val switched = if (back) SafeFiles.isLink(at) && at.canonicalFile == to.canonicalFile else !SafeFiles.isLink(at) && at.isDirectory
        if (switched) {
            library.store.update(gameId) { it.copy(cameFrom = if (back) null else from.path) }
            SafeFiles.delete(aside)
            if (!back) SafeFiles.delete(from)
            return
        }
        // stopped between setting the old place aside and filling it again
        if (!SafeFiles.isLink(at) && !at.exists() && (SafeFiles.isLink(aside) || aside.isDirectory)) aside.renameTo(at)
        // the copy outside is given up only while the game's own is plainly where it was
        if (back && !SafeFiles.isLink(at) && at.isDirectory) SafeFiles.delete(to)
    }

    private fun tidyOwn(gameId: String, back: Boolean, from: File, to: File) {
        val game = library.games().firstOrNull { it.id == gameId } ?: return
        val program = library.store.read(gameId).program?.let(::File)?.takeIf { it.isFile } ?: return
        when {
            under(program, to.absoluteFile) -> {
                library.retarget(game, program, cameFrom = if (back) null else from.path)
                SafeFiles.delete(from)
            }
            under(program, from.absoluteFile) -> {
                library.retarget(game, program, cameFrom = if (back) to.path else null)
                SafeFiles.delete(to)
            }
        }
    }

    private companion object {
        const val TAG = "DriveC"
        const val GAMES = "Games"
        const val STAGING = ".orion-moving-"
        const val ASIDE = ".orion-aside-"
    }
}
