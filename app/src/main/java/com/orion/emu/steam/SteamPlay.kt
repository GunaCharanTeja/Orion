package com.orion.emu.steam

import java.io.IOException
import kotlinx.coroutines.CancellationException
import android.content.Context
import android.net.ConnectivityManager
import com.orion.emu.container.Container
import com.orion.emu.container.ContainerManager
import com.orion.emu.container.Shortcut
import com.orion.emu.core.EnvVars
import com.orion.emu.library.ContainerChoice
import com.orion.emu.library.SaveState
import com.orion.emu.library.GameLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A Steam game as an ordinary card of the library, started through the dock and Valve's own client. */
class SteamPlay(context: Context) {

    private val app = context.applicationContext
    private val library = SteamLibrary(app)

    /** Gives an installed game its card, once. False when there is no program to start, so that the caller can say so. */
    suspend fun addToLibrary(games: GameLibrary, steam: SteamApp): Boolean {
        if (games.games().any { it.steamApp == steam.id }) return true
        val folder = steam.installFolder() ?: return false
        val root = library.folder(folder)
        val relative = steam.defaultLaunch()?.let { SteamData.relativeFile(it.executable) } ?: SteamData.guessProgram(root) ?: return false
        val program = onDisk(root, relative)
        val dos = "${SteamClientFiles.WINDOWS_ROOT}\\steamapps\\common\\$folder\\${program.second.replace('/', '\\')}"
        games.addSteam(program.first, dos, steam.name, steam.id, ContainerChoice.Automatic, com.orion.emu.library.Store.pendingId(com.orion.emu.library.Store.STEAM, steam.id.toString()))
        return true
    }

    /** The file a Windows path names, whatever the case of its letters, and that path as the files spell it. */
    private fun onDisk(folder: File, relative: String): Pair<File, String> {
        var at = folder
        val spelt = relative.split('/').joinToString("/") { part ->
            val found = at.list()?.firstOrNull { it.equals(part, ignoreCase = true) } ?: part
            at = File(at, found)
            found
        }
        return at to spelt
    }

    fun removeFromLibrary(games: GameLibrary, appId: Int) {
        games.games().filter { it.steamApp == appId }.forEach(games::remove)
    }

    /** Everything a start needs, made ready before the game's screen opens. Throws with words for the user. */
    suspend fun prepare(container: Container, shortcut: Shortcut) = withContext(Dispatchers.IO) {
        val appId = checkNotNull(appOf(shortcut)) { "This is not a Steam game" }
        val session = SteamSession.get(app)
        val saved = session.account.read() ?: error("Sign in to Steam first, on the Steam page.")
        check(!saved.expired()) { "The Steam sign-in has run out. Sign in again on the Steam page." }
        val record = library.record(appId)
        check(record != null && record.finished) { "This game is not fully installed. Install it from the Steam page." }
        val saves = SteamCloudSaves(app, appId, container.rootDir)
        if (saves.automatic && online()) {
            // newer saves of the other side are never played over without a word
            val report = try {
                saves.look().also { report -> saves.fetch(report, report.files.filter { it.fromCloud }) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Steam's cloud saves could not be checked: ${e.message}. To play anyway, turn automatic sync off under Cloud saves.", e)
            }
            check(report.files.none { it.state == SaveState.BOTH }) {
                "Saves differ between this phone and Steam's cloud. Choose which to keep under Cloud saves, then play."
            }
        }
        // Valve's client will be the one signed in from here on
        SteamDownloads.hold(app)
        try {
            session.disconnect()
            library.files.prepare(container)
            val drive = drive(container)
            File(drive, REPORT).delete()
            DockFriends(drive).clear()
            val handoff = File(drive, HANDOFF)
            handoff.parentFile?.mkdirs()
            handoff.delete()
            val bytes = SteamData.handoff(saved.name, saved.token, appId)
            try {
                handoff.createNewFile()
                handoff.setReadable(false, false)
                handoff.setReadable(true, true)
                handoff.writeBytes(bytes)
            } finally {
                bytes.fill(0)
            }
        } catch (e: Throwable) {
            // no game is coming after all
            SteamDownloads.release(app)
            throw e
        }
    }

    private fun online() = app.getSystemService(ConnectivityManager::class.java).activeNetwork != null

    /** The variables the dock reads; they hold no secret. */
    fun configure(variables: EnvVars, shortcut: Shortcut, arguments: String) {
        val appId = appOf(shortcut) ?: return
        val record = library.record(appId)
        // the launch entries of the version that is installed
        val steam = library.app(appId)?.let { listed -> if (record != null && listed.offers(record.branch)) listed.onBranch(record.branch) else listed }
        val folder = record?.installDir ?: steam?.installFolder().orEmpty()
        // without this our Wine rewrites two imports of Valve's steamclient64.dll
        variables.put("PROTON_DISABLE_LSTEAMCLIENT", "1")
        variables.remove("WINE_LSTEAMCLIENT")
        for (step in listOf("PROBE", "SESSION", "LOGIN", "LAUNCH")) variables.put("MADEIRA_STEAM_HOST_$step", "1")
        variables.put("MADEIRA_STEAM_HOST_APPID", appId)
        variables.put("MADEIRA_STEAM_HOST_LAUNCH_OPTION", shortcut.getExtra(EXTRA_LAUNCH).toIntOrNull() ?: steam?.defaultLaunch()?.index ?: 0)
        variables.put("MADEIRA_STEAM_HOST_CLIENT_DIR", SteamClientFiles.WINDOWS_ROOT)
        variables.put("MADEIRA_STEAM_HOST_EXPECTED_INSTALL", "${SteamClientFiles.WINDOWS_ROOT}\\steamapps\\common\\$folder")
        variables.put("MADEIRA_STEAM_HOST_LOG", "C:\\$REPORT")
        variables.put("MADEIRA_DOCK_AUTH_FILE", "C:\\" + HANDOFF.replace('/', '\\'))
        // a game that starts through a launcher keeps the session while anything of its folder runs
        variables.put("MADEIRA_DOCK_KEEP_ALIVE", "*")
        if (record?.customFiles == true) variables.put("MADEIRA_STEAM_HOST_CEG", "1")
        if (arguments.isNotBlank()) variables.put("MADEIRA_STEAM_HOST_ARGUMENTS", arguments.trim())
        if (!online()) variables.put("MADEIRA_DOCK_OFFLINE", "1")
        // without a chosen status the dock leaves friends alone altogether
        val friends = FriendsStatus.chosen(app)
        if (friends != FriendsStatus.OFF) variables.put("MADEIRA_DOCK_PERSONA_STATE", friends.persona)
    }

    companion object {
        const val EXTRA_APP = "steamAppId"
        const val EXTRA_LAUNCH = "steamLaunch"
        /** Set on the intent of a start that went through [prepare]. */
        const val INTENT_PREPARED = "steam_prepared"
        /** What the container runs in the game's place. */
        const val HOST_PATH = "C:\\windows\\system32\\" + SteamClientFiles.HOST_NAME
        private const val REPORT = "madeira-dock.txt"
        private const val HANDOFF = "ProgramData/Orion/launch.auth"

        @JvmStatic
        fun appOf(shortcut: Shortcut?): Int? = shortcut?.getExtra(EXTRA_APP)?.toIntOrNull()?.takeIf { it > 0 }

        private fun drive(container: Container) = File(container.rootDir, ".wine/drive_c")

        /** Friends, as the dock running in this container offers them. */
        @JvmStatic
        fun friends(container: Container) = DockFriends(drive(container))

        /** What the dock has said so far. */
        @JvmStatic
        fun report(container: Container): DockReport {
            val file = File(drive(container), REPORT)
            if (!file.isFile || file.length() > 1 shl 20) return DockReport(emptyMap())
            return DockReport.parse(runCatching { file.readText() }.getOrDefault(""))
        }

        /** Removes a hand-over the dock did not take. */
        @JvmStatic
        fun clean(context: Context) {
            ContainerManager(context).containers.forEach { File(drive(it), HANDOFF).delete() }
        }
    }
}
