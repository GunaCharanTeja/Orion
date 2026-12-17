package com.orion.emu.steam

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/** The account's games as last read from Steam, and what of them is on the phone. */
class SteamLibrary(context: Context) {

    private val app = context.applicationContext
    val files = SteamClientFiles(app)
    private val session get() = SteamSession.get(app)
    private val cache = File(app.filesDir, "steam/apps")
    /** Information of apps that only lend depots to owned ones, and the numbers the licences list. */
    private val lenders = File(cache, "lenders")
    private val numbers = File(cache, "licensed.txt")

    /** The owned games that can be installed, as last read; empty before the first reading. */
    fun cached(): List<SteamApp> {
        val given = licensed()
        return cache.listFiles().orEmpty().filter { it.extension == "vdf" }.mapNotNull { file -> parse(file)?.let { complete(it, given) } }
            .filter { it.installable }.sortedBy { it.name.lowercase() }
    }

    fun app(id: Int): SteamApp? = File(cache, "$id.vdf").takeIf { it.isFile }?.let(::parse)?.let { complete(it, licensed()) }

    private fun licensed(): Set<Int> = if (numbers.isFile) numbers.readLines().mapNotNullTo(HashSet()) { it.toIntOrNull() } else emptySet()

    private fun complete(found: SteamApp, given: Set<Int>): SteamApp {
        val owners = found.depots.mapNotNull { it.fromApp }.distinct().mapNotNull { id ->
            listOf(File(cache, "$id.vdf"), File(lenders, "$id.vdf")).firstOrNull { it.isFile }?.let(::parse)
        }.associateBy { it.id }
        return SteamData.licensed(SteamData.inherit(found, owners), given)
    }

    /** One app's description, read from its file once for as long as the file stays as it is. */
    private fun parse(file: File): SteamApp? {
        val stamp = "${file.lastModified()} ${file.length()}"
        parsed[file.path]?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { SteamData.app(SteamData.keyValues(file.readBytes())) }
            .onFailure { Log.w(TAG, "${file.name} could not be read", it) }.getOrNull()
            ?.also { parsed[file.path] = stamp to it }
    }

    private fun keep(id: Int, text: ByteArray, folder: File = cache) {
        folder.mkdirs()
        val part = File(folder, "$id.part")
        part.writeBytes(text)
        val target = File(folder, "$id.vdf")
        if (!part.renameTo(target)) {
            target.delete()
            part.renameTo(target)
        }
    }

    /** Reads the whole owned library from Steam again. */
    suspend fun refresh(progress: (Int, Int) -> Unit = { _, _ -> }): List<SteamApp> {
        val answer = session.ownedApps(progress)
        val owned = answer.apps
        owned.forEach { (id, text) -> keep(id, text) }
        val borrowed = owned.keys.mapNotNull { id -> parse(File(cache, "$id.vdf")) }
            .flatMap { it.depots }.filter { it.manifest == 0L }.mapNotNullTo(HashSet()) { it.fromApp }
        val missing = borrowed.filter { it !in owned }
        if (missing.isNotEmpty()) session.appInfo(missing).forEach { (id, text) -> keep(id, text, lenders) }
        // what the account no longer owns leaves the list; what is installed keeps its description
        val installed = installed().keys
        cache.listFiles().orEmpty().filter { it.isFile }.forEach { file ->
            val id = file.nameWithoutExtension.toIntOrNull()
            if (id == null || (id !in owned && id !in installed)) file.delete()
        }
        cache.mkdirs()
        numbers.writeText(answer.numbers.joinToString("\n"))
        return cached()
    }

    /** One game's information as it is now, with the manifests its depots take from other apps. */
    suspend fun current(id: Int): Pair<SteamApp, Map<Int, SteamApp>> {
        val text = session.appInfo(listOf(id))[id] ?: error("Steam gave no information about this game")
        keep(id, text)
        val found = checkNotNull(parse(File(cache, "$id.vdf"))) { "Steam's information about this game could not be read" }
        val ownerIds = found.depots.mapNotNull { it.fromApp }.toSet()
        val owners = if (ownerIds.isEmpty()) emptyMap() else session.appInfo(ownerIds)
            .mapNotNull { (owner, bytes) -> SteamData.app(SteamData.keyValues(bytes))?.let { owner to it } }.toMap()
        return SteamData.licensed(SteamData.inherit(found, owners), licensed()) to owners
    }

    // ---------------------------------------------------------------- installed

    private fun recordFile(appId: Int) = File(files.steamApps, "appmanifest_$appId.acf")

    fun record(appId: Int): SteamData.Record? = recordFile(appId).takeIf { it.isFile }?.let { SteamData.record(it.readBytes()) }

    /** The finished installs, by app id. */
    fun installed(): Map<Int, SteamData.Record> = files.steamApps.listFiles().orEmpty()
        .filter { it.name.startsWith("appmanifest_") && it.name.endsWith(".acf") }
        .mapNotNull { SteamData.record(it.readBytes()) }
        .filter { it.finished && it.appId !in SteamData.NOT_GAMES }
        .associateBy { it.appId }

    fun folder(installDir: String) = File(files.common, installDir)

    /** The installed games for which what was last read from Steam names a newer build. */
    fun updates(): Set<Int> = installed().values.filter { record -> (app(record.appId)?.buildOn(record.branch) ?: 0L) > record.buildId }.mapTo(HashSet()) { it.appId }

    /** Asks Steam about the installed games only, then answers like [updates]. */
    suspend fun lookForUpdates(): Set<Int> {
        val here = installed().keys
        if (here.isNotEmpty()) session.appInfo(here).forEach { (id, text) -> keep(id, text) }
        return updates()
    }

    // ---------------------------------------------------------------- where games lie

    /** The folder new games go under, as last chosen; null for Orion's own storage. */
    var base: String?
        get() = app.getSharedPreferences("steam", Context.MODE_PRIVATE).getString("base", null)
        set(value) = app.getSharedPreferences("steam", Context.MODE_PRIVATE).edit().putString("base", value).apply()

    /** The folder outside Orion's storage that holds a game, or null. */
    fun elsewhere(installDir: String): File? = folder(installDir).takeIf(SafeFiles::isLink)?.canonicalFile

    /**
     * The game's folder, made if need be. One that goes under [wanted] is reached through a link from its place beside
     * Valve's client, which therefore finds every game where it looks for it. A game stays where it was begun.
     */
    fun place(installDir: String, wanted: String?): File {
        val at = folder(installDir)
        if (SafeFiles.isLink(at)) {
            val real = at.canonicalFile
            check(real.isDirectory || (real.parentFile?.isDirectory == true && real.mkdirs())) { "The storage that holds this game is not there" }
            return at
        }
        if (at.isDirectory) return at
        check(files.common.isDirectory || files.common.mkdirs()) { "the games' folder could not be made" }
        if (wanted == null) {
            check(at.mkdirs()) { "the game's folder could not be made" }
        } else {
            val real = File(wanted, installDir)
            check(real.isDirectory || real.mkdirs()) { "Orion cannot write to $wanted" }
            Files.createSymbolicLink(at.toPath(), real.toPath())
        }
        return at
    }

    private fun deleteFolder(installDir: String) {
        val at = folder(installDir)
        // only a folder that carries the game's own name is followed to and deleted
        elsewhere(installDir)?.takeIf { it.name.equals(installDir, true) }?.let(SafeFiles::delete)
        SafeFiles.delete(at)
    }

    /** Removes what was fetched of a game that is not installed. */
    fun discard(appId: Int) {
        if (record(appId) != null) return
        val folder = app(appId)?.installFolder() ?: return
        // two apps can name the same folder
        if (installed().values.none { it.installDir.equals(folder, true) }) deleteFolder(folder)
    }

    // ---------------------------------------------------------------- records

    fun writeRecord(appId: Int, text: String) {
        files.steamApps.mkdirs()
        val part = File(files.steamApps, "appmanifest_$appId.part")
        part.writeText(text)
        val target = recordFile(appId)
        if (!part.renameTo(target)) {
            target.delete()
            check(part.renameTo(target)) { "the install record could not be written" }
        }
    }

    fun forgetRecord(appId: Int) {
        recordFile(appId).delete()
        SteamVerified.forget(app, appId)
    }

    /** Removes a game's files and its record, and what only it had borrowed. Saves inside containers stay. */
    fun uninstall(appId: Int) {
        val record = record(appId) ?: return forgetRecord(appId)
        drop(record)
        leftovers().filter { it.appId in record.lenders }.forEach(::drop)
    }

    /** Removes a record, and its folder unless another record names the same one. */
    private fun drop(record: SteamData.Record) {
        forgetRecord(record.appId)
        if (installed().values.none { it.installDir.equals(record.installDir, true) }) deleteFolder(record.installDir)
    }

    /**
     * Records Orion wrote for apps the account does not own, because a game borrowed their depots, that no installed
     * game borrows from any more: their files have no game left to be reached through.
     */
    fun leftovers(): List<SteamData.Record> {
        val here = installed()
        val borrowed = here.values.flatMapTo(HashSet()) { it.lenders }
        return here.values.filter { it.appId !in borrowed && !File(cache, "${it.appId}.vdf").isFile && File(lenders, "${it.appId}.vdf").isFile }
    }

    fun discardLeftover(appId: Int) {
        leftovers().firstOrNull { it.appId == appId }?.let(::drop)
    }

    fun forgetAccount() {
        cache.deleteRecursively()
    }

    private companion object {
        const val TAG = "SteamLibrary"
        // for the whole app: every screen that shows Steam asks for the same descriptions
        val parsed = ConcurrentHashMap<String, Pair<String, SteamApp>>()
    }
}
