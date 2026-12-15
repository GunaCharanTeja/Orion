// Depot selection, the launch entries and the install record follow BCD (thebcd69/bcd-games, GPL-3.0);
// see steamdock/MODIFICATIONS.md. This file has no Android parts, so that it can be tested on a PC.
package com.orion.emu.steam

import `in`.dragonbra.javasteam.types.KeyValue
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64

data class SteamDepot(
    val id: Int,
    val os: String,
    val arch: String,
    val language: String,
    val lowViolence: Boolean,
    val dlc: Int?,
    /** Lives in another app's install: the DirectX and Visual C++ redistributables, and a few launchers. */
    val sharedInstall: Boolean,
    /** The app this depot belongs to, when it is not the one that lists it. */
    val fromApp: Int?,
    /** The public branch's manifest, or 0. */
    val manifest: Long,
    val downloadBytes: Long,
    val diskBytes: Long,
    /** The manifests of the other branches (versions), by lower-case branch name. */
    val builds: Map<String, SteamBuild> = emptyMap(),
)

/** One depot as a branch other than the public one lists it. */
data class SteamBuild(val manifest: Long, val downloadBytes: Long, val diskBytes: Long)

/** A version of a game that Steam offers besides the default: a beta branch, as "dx11_non-rt" or an older release. */
data class SteamBranch(val name: String, val buildId: Long, val description: String, val locked: Boolean, val updated: Long)

data class SteamLaunch(
    val index: Int,
    val executable: String,
    val arguments: String,
    val workingDir: String,
    val type: String,
    val os: String,
    val arch: String,
    val betaKey: String,
    val requiredDlc: String,
    val label: String,
)

data class SteamApp(
    val id: Int,
    val name: String,
    val type: String,
    val os: String,
    val installDir: String,
    val buildId: Long,
    val depots: List<SteamDepot>,
    val launches: List<SteamLaunch>,
    val languages: Set<String>,
    /** Every branch but the default, which Steam calls "public". */
    val branches: List<SteamBranch> = emptyList(),
    /** The branch this view of the app is on. */
    val branch: String = PUBLIC,
) {
    val playable: Boolean get() = type.equals("game", true) || type.equals("demo", true)

    /** Owned apps that can be installed for Windows at all. */
    val installable: Boolean
        get() = playable && (os.isBlank() || os.contains("windows", true)) && installFolder() != null &&
            depots().any { it.manifest != 0L || it.fromApp != null }

    fun installFolder(): String? = SteamData.folderName(installDir)

    /** The versions a player can pick: the default, and every branch that needs no password. */
    fun versions(): List<SteamBranch> = branches.filter { !it.locked }

    fun offers(name: String): Boolean = name.equals(PUBLIC, true) || versions().any { it.name.equals(name, true) }

    /** The build of a branch as Steam lists it now, or 0 when the branch is gone. */
    fun buildOn(name: String): Long =
        if (name.equals(PUBLIC, true)) buildId else versions().firstOrNull { it.name.equals(name, true) }?.buildId ?: 0L

    /**
     * The app as [name] has it: its build, and every depot at the manifest that branch lists. A depot the branch does not
     * list drops out. Depots taken from another app stay as they are, since the branch belongs to this app.
     */
    fun onBranch(name: String): SteamApp {
        val chosen = versions().firstOrNull { it.name.equals(name, true) } ?: return if (name.equals(PUBLIC, true)) this else copy(depots = emptyList())
        return copy(
            buildId = chosen.buildId, branch = chosen.name,
            depots = depots.map { depot ->
                val build = depot.builds[chosen.name.lowercase()]
                when {
                    depot.fromApp != null -> depot
                    build == null -> depot.copy(manifest = 0)
                    else -> depot.copy(manifest = build.manifest, downloadBytes = build.downloadBytes, diskBytes = build.diskBytes.takeIf { it > 0 } ?: depot.diskBytes)
                }
            },
        )
    }

    /** The language of the downloaded packs: the wanted one when the app has a pack for it, else English. Only picks files. */
    fun depotLanguage(wanted: String): String = if (depots.any { it.language.equals(wanted, true) }) wanted else "english"

    /**
     * The language the game is told to run in: the wanted one when the game lists it or has a pack for it, else English.
     * Most games hold every language in their common files and pick one by what the client tells them, so this is not
     * the language of the packs: asking for French must stay French when no file of the game is French.
     */
    fun gameLanguage(wanted: String): String =
        if (languages.any { it.equals(wanted, true) } || depots.any { it.language.equals(wanted, true) }) wanted.lowercase() else "english"

    /**
     * The depots a Windows install takes: for Windows, for 64-bit (32-bit where an app only has those), common or in the
     * language, no DLC, no low-violence variants, and none of the redistributables that Wine already supplies.
     */
    fun depots(language: String = "english", dlc: Set<Int> = emptySet()): List<SteamDepot> = pick(language) { it == null || it in dlc }

    /** The DLC that has files of its own for Windows, as far as the account's licences let its depots through. */
    fun dlcs(language: String = "english"): List<Dlc> =
        pick(language) { it != null }.filter { it.manifest != 0L }.groupBy { checkNotNull(it.dlc) }.map { (id, list) -> Dlc(id, list) }.sortedBy { it.id }

    private fun pick(language: String, dlcWanted: (Int?) -> Boolean): List<SteamDepot> {
        val pack = depotLanguage(language)
        fun select(arch: String, dlcOk: (Int?) -> Boolean) = depots.filter { d ->
            (d.os.isBlank() || d.os.contains("windows", true)) && dlcOk(d.dlc) && !d.lowViolence &&
                !(d.sharedInstall && d.fromApp !in SteamData.REQUIRED_SHARED) &&
                (d.arch.isEmpty() || d.arch == arch) && (d.language.isEmpty() || d.language.equals(pack, true))
        }.sortedBy { it.id }
        // 64-bit, unless the game itself has only 32-bit depots; whatever DLC is asked for follows that
        val bits = if (select("64") { it == null }.none { it.arch == "64" } && depots.any { it.arch == "32" }) "32" else "64"
        return select(bits, dlcWanted)
    }

    fun diskBytes(language: String = "english", dlc: Set<Int> = emptySet()): Long =
        depots(language, dlc).sumOf { if (it.diskBytes > 0) it.diskBytes else it.downloadBytes }

    fun downloadBytes(language: String = "english", dlc: Set<Int> = emptySet()): Long = depots(language, dlc).sumOf { it.downloadBytes }

    /** The launch entries a Windows player can pick, Steam's own order. */
    fun windowsLaunches(): List<SteamLaunch> {
        fun fitting(dlcOk: (SteamLaunch) -> Boolean) = launches.filter { l ->
            (l.os.isBlank() || l.os.contains("windows", true)) && (l.betaKey.isEmpty() || l.betaKey.equals(branch, true)) && dlcOk(l) &&
                l.type.lowercase() !in NOT_FOR_PLAYING && SteamData.relativeFile(l.executable) != null
        }
        // a game whose every entry asks for some DLC still has a program to start: the card must not stay empty
        val fits = fitting { it.requiredDlc.isEmpty() }.ifEmpty { fitting { true } }
        val narrow = fits.filter { it.arch != "32" }
        return narrow.ifEmpty { fits }
    }

    /** The entry Play starts when the user has picked none. */
    fun defaultLaunch(): SteamLaunch? = windowsLaunches().let { all ->
        all.firstOrNull { it.type.equals("default", true) } ?: all.firstOrNull { it.type.isEmpty() || it.type.equals("none", true) } ?: all.firstOrNull()
    }

    private companion object {
        val NOT_FOR_PLAYING = setOf("server", "editor", "vr", "openvroverlay", "osvr")
    }

}

/** The depots of one piece of DLC. */
data class Dlc(val id: Int, val depots: List<SteamDepot>) {
    val diskBytes: Long get() = depots.sumOf { if (it.diskBytes > 0) it.diskBytes else it.downloadBytes }
}

/** One depot as it was installed. */
data class InstalledDepot(val id: Int, val manifest: Long, val size: Long, val dlc: Int? = null)

/** Steam's name for the default branch. */
const val PUBLIC = "public"

object SteamData {

    /** Apps whose shared depots a game cannot start without: 4099820, Ubisoft Connect Services. */
    val REQUIRED_SHARED = setOf(4099820)

    /** Steam's own redistributables and runtimes, which are not games. */
    val NOT_GAMES = setOf(228980, 3340990)

    fun keyValues(text: ByteArray): KeyValue = KeyValue().also { root ->
        require(root.readAsText(ByteArrayInputStream(text))) { "unreadable app information" }
    }

    private fun KeyValue.child(name: String): KeyValue? = children.firstOrNull { name.equals(it.name, true) }
    private fun KeyValue?.text(name: String): String = this?.child(name)?.value.orEmpty()
    private fun KeyValue?.number(name: String): Long = text(name).toLongOrNull() ?: 0

    /** An app as Steam's product information describes it; [root] is its `appinfo` section. */
    fun app(root: KeyValue): SteamApp? {
        val id = root.number("appid").toInt()
        val common = root.child("common")
        val config = root.child("config")
        val depots = root.child("depots")
        val name = common.text("name")
        if (id <= 0 || name.isEmpty()) return null
        val languages = (common?.child("supported_languages") ?: common?.child("languages"))?.children
            ?.mapNotNull { it.name?.lowercase() }?.take(64)?.toSet().orEmpty()
        return SteamApp(
            id, name, common.text("type"), common.text("oslist"), config.text("installdir"),
            depots?.child("branches")?.child("public").number("buildid"),
            depots?.children.orEmpty().mapNotNull { depot(it, id) },
            config?.child("launch")?.children.orEmpty().mapNotNull(::launch).sortedBy { it.index }.take(32),
            languages,
            depots?.child("branches")?.children.orEmpty().mapNotNull(::branch).take(32),
        )
    }

    private fun branch(node: KeyValue): SteamBranch? {
        val name = node.name?.trim().orEmpty()
        if (name.isEmpty() || name.length > 64 || name.equals(PUBLIC, true) || name.any { it.code < 32 }) return null
        return SteamBranch(name, node.number("buildid"), node.text("description").take(200), node.text("pwdrequired") == "1", node.number("timeupdated"))
    }

    private fun depot(node: KeyValue, app: Int): SteamDepot? {
        val id = node.name?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val config = node.child("config")
        val public = node.child("manifests")?.child("public")
        // newer product information: manifests/public/{gid,size,download}; older: manifests/public = gid
        val manifest = public?.let { it.child("gid")?.value ?: it.value }?.toLongOrNull() ?: 0
        val largest = node.number("maxsize")
        val builds = node.child("manifests")?.children.orEmpty().mapNotNull { other ->
            val name = other.name?.lowercase()?.takeIf { it.isNotEmpty() && it != PUBLIC } ?: return@mapNotNull null
            val gid = other.let { it.child("gid")?.value ?: it.value }?.toLongOrNull() ?: return@mapNotNull null
            name to SteamBuild(gid, other.number("download"), other.number("size"))
        }.take(32).toMap()
        return SteamDepot(
            id, config.text("oslist"), config.text("osarch"), config.text("language"), config.text("lowviolence") == "1",
            node.text("dlcappid").toIntOrNull(), node.text("sharedinstall") == "1",
            node.text("depotfromapp").toIntOrNull()?.takeIf { it != app },
            manifest, public.number("download"), public.number("size").takeIf { it > 0 } ?: largest, builds,
        )
    }

    private fun launch(node: KeyValue): SteamLaunch? {
        val index = node.name?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val executable = node.text("executable")
        if (executable.isEmpty() || executable.length > 512) return null
        val config = node.child("config")
        return SteamLaunch(
            index, executable, node.text("arguments").take(2048), node.text("workingdir").take(512), node.text("type"),
            config.text("oslist"), config.text("osarch"), config.text("betakey"), config.text("ownsdlc"), node.text("description").take(256),
        )
    }

    /** A depot taken from another app often has no manifest here; its owner's information has it. */
    fun inherit(app: SteamApp, owners: Map<Int, SteamApp>): SteamApp = app.copy(depots = app.depots.map { local ->
        val source = local.fromApp?.let { owners[it] }?.depots?.firstOrNull { it.id == local.id }
        if (local.manifest != 0L || source == null) local else local.copy(
            os = local.os.ifEmpty { source.os }, arch = local.arch.ifEmpty { source.arch },
            language = local.language.ifEmpty { source.language }, lowViolence = local.lowViolence || source.lowViolence,
            manifest = source.manifest, downloadBytes = source.downloadBytes, diskBytes = source.diskBytes,
        )
    })

    /**
     * The app with only the depots the account's licences list, by [numbers] of apps and depots. An app that none of
     * its depots are listed for, as a free one, keeps them all.
     */
    fun licensed(app: SteamApp, numbers: Set<Int>): SteamApp {
        val given = app.depots.filter { it.id in numbers }
        return if (given.none { it.manifest != 0L || it.fromApp != null }) app else app.copy(depots = given)
    }

    /** A game's folder under `steamapps/common`: one plain name, since it comes from outside. */
    fun folderName(raw: String): String? = raw.trim().takeIf {
        it.isNotEmpty() && it.length <= 128 && it != "." && it != ".." && !it.endsWith(".") &&
            it.none { c -> c.code < 32 || c in "\\/:*?\"<>|" }
    }

    /**
     * The game's own program, for a game whose Steam entries name none that exists: the largest .exe within three folders
     * that is no installer, uninstaller, redistributable or helper. Forward slashes, relative to [root].
     */
    fun guessProgram(root: java.io.File): String? {
        val notTheGame = Regex("unins|setup|install|redist|dxwebsetup|dotnet|crash|report|cleanup|updater|touchup|helper", RegexOption.IGNORE_CASE)
        var best: Pair<String, Long>? = null
        fun walk(dir: java.io.File, prefix: String, depth: Int) {
            for (file in dir.listFiles().orEmpty()) {
                if (file.isDirectory) {
                    if (depth < 3 && !file.name.startsWith(".")) walk(file, prefix + file.name + "/", depth + 1)
                } else if (file.extension.equals("exe", true) && !notTheGame.containsMatchIn(file.name) && file.length() > (best?.second ?: -1L)) {
                    best = prefix + file.name to file.length()
                }
            }
        }
        walk(root, "", 1)
        return best?.first
    }

    /** A file inside a game's folder, with forward slashes, or null for a path that would leave it. */
    fun relativeFile(raw: String): String? {
        val parts = raw.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." || ':' in it || it.any { c -> c.code < 32 } }) return null
        return parts.joinToString("/")
    }

    // ---------------------------------------------------------------- the install record

    private fun quoted(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    /** `appmanifest_<id>.acf`, written the way Valve's client writes it for a finished install. */
    fun manifest(
        appId: Int, name: String, installDir: String, buildId: Long, steamId: Long, depots: List<InstalledDepot>,
        shared: List<Pair<Int, Int>> = emptyList(), customFiles: List<String> = emptyList(), language: String = "english",
        now: Long = System.currentTimeMillis() / 1000, branch: String = PUBLIC,
    ): String = buildString {
        fun line(depth: Int, key: String, value: Any) = append("\t".repeat(depth)).append('"').append(key).append("\"\t\t\"").append(quoted(value.toString())).append("\"\n")
        fun block(depth: Int, key: String, content: () -> Unit) {
            append("\t".repeat(depth)).append('"').append(key).append("\"\n").append("\t".repeat(depth)).append("{\n")
            content()
            append("\t".repeat(depth)).append("}\n")
        }
        block(0, "AppState") {
            line(1, "appid", appId)
            line(1, "universe", 1)
            line(1, "name", name)
            line(1, "StateFlags", 4) // fully installed
            line(1, "installdir", installDir)
            line(1, "LastUpdated", now)
            line(1, "LastPlayed", 0)
            line(1, "SizeOnDisk", depots.sumOf { it.size })
            line(1, "StagingSize", 0)
            line(1, "buildid", buildId)
            line(1, "LastOwner", steamId)
            line(1, "DownloadType", 1)
            line(1, "UpdateResult", 0)
            for (key in listOf("BytesToDownload", "BytesDownloaded", "BytesToStage", "BytesStaged")) line(1, key, 0)
            line(1, "TargetBuildID", buildId)
            line(1, "AutoUpdateBehavior", 0)
            line(1, "AllowOtherDownloadsWhileRunning", 0)
            line(1, "ScheduledAutoUpdate", 0)
            if (depots.isNotEmpty()) block(1, "InstalledDepots") {
                for (depot in depots.sortedBy { it.id }) block(2, depot.id.toString()) {
                    line(3, "manifest", depot.manifest.toULong())
                    line(3, "size", depot.size)
                    depot.dlc?.let { line(3, "dlcappid", it) }
                }
            }
            if (shared.isNotEmpty()) block(1, "SharedDepots") { for ((depot, owner) in shared.sortedBy { it.first }) line(2, depot.toString(), owner) }
            if (customFiles.isNotEmpty()) block(1, "CheckGuid") {
                customFiles.take(256).forEachIndexed { i, path -> line(2, i.toString(), path.replace('/', '\\')) }
            }
            // the branch is told the way Valve's client tells it, so that the client does not take the files for the default
            block(1, "UserConfig") {
                line(2, "language", language)
                if (!branch.equals(PUBLIC, true)) line(2, "BetaKey", branch)
            }
            block(1, "MountedConfig") {
                line(2, "language", language)
                if (!branch.equals(PUBLIC, true)) line(2, "BetaKey", branch)
            }
        }
    }

    /** What an install record says was installed. */
    data class Record(
        val appId: Int, val name: String, val installDir: String, val buildId: Long, val depots: List<InstalledDepot>,
        val customFiles: Boolean, val finished: Boolean,
        /** The apps whose depots this one borrows. */
        val lenders: Set<Int> = emptySet(),
        /** The branch the files are of; "public" is the default. */
        val branch: String = PUBLIC,
        /** The language the game was downloaded in, in Steam's words. */
        val language: String = "english",
    ) {
        /** The DLC whose files are installed. */
        val dlc: Set<Int> get() = depots.mapNotNullTo(HashSet()) { it.dlc }
    }

    fun record(text: ByteArray): Record? {
        val state = runCatching { keyValues(text) }.getOrNull()?.takeIf { it.name.equals("AppState", true) } ?: return null
        val id = state.number("appid").toInt()
        val folder = folderName(state.text("installdir"))
        if (id <= 0 || folder == null) return null
        val depots = state.child("InstalledDepots")?.children.orEmpty().mapNotNull { node ->
            val depot = node.name?.toIntOrNull() ?: return@mapNotNull null
            InstalledDepot(depot, node.text("manifest").toULongOrNull()?.toLong() ?: 0, node.number("size"), node.text("dlcappid").toIntOrNull())
        }
        val lenders = state.child("SharedDepots")?.children.orEmpty().mapNotNullTo(HashSet()) { it.value?.toIntOrNull() }
        val branch = state.child("UserConfig").text("BetaKey").trim().take(64).ifEmpty { PUBLIC }
        val language = state.child("UserConfig").text("language").trim().lowercase().take(32).ifEmpty { "english" }
        return Record(id, state.text("name"), folder, state.number("buildid"), depots, state.child("CheckGuid") != null, state.number("StateFlags") == 4L, lenders, branch, language)
    }

    // ---------------------------------------------------------------- the sign-in handed to the dock

    /** The Steam account a refresh token belongs to: the `sub` of its body. Only Valve accepting it proves anything. */
    fun tokenSubject(token: String): Long? {
        val parts = token.split('.')
        if (token.length > 8192 || parts.size != 3) return null
        return runCatching {
            val body = Base64.getUrlDecoder().decode(parts[1].trimEnd('=').replace('+', '-').replace('/', '_'))
            JSONObject(String(body, Charsets.UTF_8)).getString("sub").toLong()
        }.getOrNull()
    }

    /** When a refresh token runs out, in seconds since 1970, or null when it does not say. */
    fun tokenExpiry(token: String): Long? = runCatching {
        JSONObject(String(Base64.getUrlDecoder().decode(token.split('.')[1].trimEnd('=')), Charsets.UTF_8)).getLong("exp")
    }.getOrNull()

    /** The one-use file the dock reads and deletes (`MDOCK001`, steamdock/src/auth.c). */
    fun handoff(account: String, token: String, appId: Int): ByteArray {
        val steamId = requireNotNull(tokenSubject(token)) { "the saved sign-in has to be renewed" }
        val name = account.toByteArray(Charsets.UTF_8)
        val secret = token.toByteArray(Charsets.UTF_8)
        require(name.size in 1..64 && name.all { it in 33..126 }) { "this account name cannot be handed over" }
        require(secret.size in 1..8192 && secret.all { val c = it.toInt().toChar(); c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "._-" }) {
            "this sign-in cannot be handed over"
        }
        require(steamId ushr 56 == 1L && (steamId ushr 52) and 15 == 1L && (steamId ushr 32) and 0xfffff == 1L && steamId and 0xffffffffL != 0L) {
            "this is not a Steam user account"
        }
        require(appId > 0) { "no game" }
        val out = ByteArrayOutputStream()
        fun little(value: Long, bytes: Int) = repeat(bytes) { out.write((value ushr (it * 8)).toInt() and 0xff) }
        out.write("MDOCK001".toByteArray(Charsets.US_ASCII))
        little(steamId, 8)
        little(appId.toLong(), 4)
        little(name.size.toLong(), 2)
        little(secret.size.toLong(), 2)
        out.write(name)
        out.write(secret)
        return out.toByteArray()
    }
}

/** The dock's report: `[steam-host] <round> <field>=<number>` lines. */
data class DockReport(val fields: Map<String, Long>) {
    /** How the dock ended, or null while it runs. */
    val result: Int? get() = fields["probe-result"]?.toInt()
    val gameRunning: Boolean get() = fields["launch-game-running"] == 1L
    /** The game ran and everything of it has closed, so there is nothing left to show. */
    val gameOver: Boolean get() = result == 0 && fields["launch-game-ended"] == 1L

    /** What to tell the user, or null while nothing is wrong. */
    fun failure(): String? {
        val code = result?.takeIf { it != 0 } ?: return null
        val connection = fields["session-connection-result"]
        return when (code) {
            30 -> "This build of Valve's client is not one the dock supports. Reinstall the client files on the Steam page."
            34 -> when {
                fields["session-authenticated-online"] == 1L -> "Steam signed in, but did not confirm the licence in time. Try again."
                connection in setOf(5L, 15L, 18L, 26L, 27L, 94L) -> "Steam no longer accepts this sign-in. Sign out on the Steam page and sign in again."
                connection == 3L -> "Valve's client could not reach Steam. Check the network, VPN and DNS filters."
                else -> "Steam's sign-in did not finish. Check the connection and try again."
            }
            35 -> "Steam does not confirm a licence for this game on the signed-in account."
            37 -> "The sign-in could not be handed to Valve's client."
            40 -> "This build of Valve's client lacks what the dock needs to start games."
            41 -> "Valve's client does not see the game in its folder. Verify the files on the Steam page."
            42 -> "Steam's entries in the Windows registry could not be written."
            43, 44 -> "Valve's client did not take the request to start the game."
            45 -> "Valve's client refused to start the game."
            48 -> "Steam has to update something this game depends on before it can start."
            49 -> "Valve's client could not prepare this game's program for this account."
            50, 51, 52 -> "This game cannot be started offline yet. Start it once while online."
            else -> "Valve's client could not start the game (code $code)."
        }
    }

    companion object {
        private val LINE = Regex("""^\[steam-host] \S+ ([a-z0-9-]{1,64})=(-?\d{1,19})\s*$""")

        fun parse(text: String): DockReport {
            val fields = LinkedHashMap<String, Long>()
            for (line in text.lineSequence().take(4000)) {
                val match = LINE.find(line) ?: continue
                fields[match.groupValues[1]] = match.groupValues[2].toLongOrNull() ?: continue
            }
            return DockReport(fields)
        }
    }
}
