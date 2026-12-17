package com.orion.emu.steam

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import android.content.Context
import android.net.ConnectivityManager
import android.os.StatFs
import android.system.Os
import android.util.Log
import com.orion.emu.library.GameLibrary
import `in`.dragonbra.javasteam.enums.EDepotFileFlag
import `in`.dragonbra.javasteam.steam.steamclient.SteamClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Download(
    val appId: Int,
    val name: String,
    val verify: Boolean = false,
    val step: Step = Step.WAITING,
    /** 0 to 1 within the step; null while it cannot be told. */
    val progress: Float? = null,
    val error: String? = null,
    /** Bytes a second coming over the network; 0 while not known. */
    val speed: Long = 0,
    /** Seconds left at the pace of the last few seconds, counted in bytes written; 0 while not known. */
    val secondsLeft: Long = 0,
    /** Read back from the written queue after the app was closed while it ran: it goes on by itself, from what is on the phone. */
    val resumed: Boolean = false,
    /** Bytes of the game that are on the phone, and the game's whole size; 0 while not known. */
    val done: Long = 0,
    val total: Long = 0,
    /** What a finished one has to say, as the result of a check. */
    val note: String? = null,
    /** The folder a new install goes under; null for Orion's own storage. */
    val base: String? = null,
    /** What the file lists show about the game's anti-cheat, once they are read. */
    val warning: String? = null,
    /** The version (branch) to install; null keeps the one installed, or the default for a new game. */
    val branch: String? = null,
    /** The DLC to install with the game; null keeps what is installed. */
    val dlc: Set<Int>? = null,
    /** The language to install in, in Steam's words; null keeps the one installed, or the player's choice for a new game. */
    val language: String? = null,
    /** The game was installed when this began: a check or an update. */
    val had: Boolean = false,
    /** Files of the game have been changed, so that until this finishes it does not count as installed. */
    val changed: Boolean = false,
    /** The record a finished one wrote, there for the screens before the library has been read again. */
    val record: SteamData.Record? = null,
) {
    enum class Step { WAITING, CLIENT, ASKING, CHECKING, GAME, FINISHING, OFFLINE, PAUSED, FAILED, DONE }

    /** Being worked on, or about to be without anyone having to ask. */
    val running: Boolean get() = step != Step.DONE && step != Step.FAILED && step != Step.PAUSED
    /** Begun and not finished, whether it is moving or not. */
    val unfinished: Boolean get() = step != Step.DONE
}

/**
 * The queue of games being fetched, one at a time. [SteamDownloadService] keeps the app alive while it works.
 * The queue is written down, so that what was running goes on after the app was closed, and what was paused stays
 * paused. What is on the phone is never taken on trust: [SteamFetch] proves it again.
 */
object SteamDownloads {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val all = MutableStateFlow<Map<Int, Download>>(emptyMap())
    val state: StateFlow<Map<Int, Download>> = all.asStateFlow()
    private var worker: Job? = null
    /** A stopped worker still putting its files down, or a deletion still going on; the next worker waits for it. */
    private var ending: Job? = null
    private var active: Int? = null
    /** While a game starts and runs nothing is fetched: Valve's client holds the sign-in then. */
    private var held = false
    private var loaded = false
    private var restored = false

    /** Counts finished installs, so that screens read the library again. */
    private val finished = MutableStateFlow(0)
    val installs: StateFlow<Int> = finished.asStateFlow()

    /** Reads the written queue, once in the life of the app, and carries on with what was running. */
    @Synchronized
    fun restore(context: Context) {
        show(context)
        if (restored) return
        restored = true
        wake(context)
    }

    /** Reads the written queue for the screens, without starting anything. */
    @Synchronized
    fun show(context: Context) {
        if (loaded) return
        loaded = true
        val written = runCatching {
            val list = JSONArray(file(context).readText())
            (0 until list.length()).map { list.getJSONObject(it) }.map { item ->
                val step = runCatching { Download.Step.valueOf(item.getString("step")) }.getOrDefault(Download.Step.PAUSED)
                val carries = step != Download.Step.PAUSED && step != Download.Step.FAILED
                Download(
                    item.getInt("app"), item.getString("name"), item.optBoolean("verify"),
                    if (step == Download.Step.PAUSED || step == Download.Step.FAILED) step else Download.Step.WAITING,
                    item.optDouble("progress", -1.0).takeIf { it >= 0 }?.toFloat(),
                    item.optString("error").ifEmpty { null },
                    done = item.optLong("done"), total = item.optLong("total"),
                    base = item.optString("base").ifEmpty { null },
                    branch = item.optString("branch").ifEmpty { null },
                    dlc = item.optString("dlc").takeIf { item.has("dlc") }?.split(',')?.mapNotNullTo(HashSet()) { it.toIntOrNull() },
                    language = item.optString("language").ifEmpty { null },
                    had = item.optBoolean("had"), changed = item.optBoolean("changed"), resumed = carries,
                )
            }
        }.getOrDefault(emptyList())
        all.update { now -> written.associateBy { it.appId } + now }
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, "steam/queue.json")

    @Synchronized
    private fun save(context: Context) {
        restore(context)
        val list = JSONArray()
        all.value.values.filter { it.unfinished }.forEach { item ->
            list.put(
                JSONObject().put("app", item.appId).put("name", item.name).put("verify", item.verify).put("step", item.step.name)
                    .put("progress", item.progress?.toDouble() ?: -1.0).put("error", item.error.orEmpty())
                    .put("done", item.done).put("total", item.total).put("base", item.base.orEmpty()).put("branch", item.branch.orEmpty()).put("language", item.language.orEmpty()).apply { item.dlc?.let { put("dlc", it.joinToString(",")) } }
                    .put("had", item.had).put("changed", item.changed),
            )
        }
        val target = file(context)
        runCatching {
            target.parentFile?.mkdirs()
            val part = File(target.path + ".part")
            part.writeText(list.toString())
            if (!part.renameTo(target)) {
                target.delete()
                part.renameTo(target)
            }
        }.onFailure { Log.w(TAG, "The queue could not be written", it) }
    }

    /** Starts the service and a worker when something waits and nothing forbids it. */
    private fun wake(context: Context) {
        if (held || all.value.values.none { it.running }) return
        runCatching { SteamDownloadService.start(context) }.onFailure { Log.w(TAG, "The download service did not start", it) }
        run(context.applicationContext)
    }

    @Synchronized
    fun start(context: Context, appId: Int, name: String, verify: Boolean = false, base: String? = null, branch: String? = null, dlc: Set<Int>? = null, language: String? = null) {
        restore(context)
        if (all.value[appId]?.running == true) return
        val before = all.value[appId]
        val left = before?.takeIf { it.unfinished }
        all.update { it + (appId to Download(appId, name, verify, base = base ?: before?.base, branch = branch ?: left?.branch, dlc = dlc ?: left?.dlc, language = language ?: left?.language, had = left?.had == true, changed = left?.changed == true)) }
        save(context)
        wake(context)
    }

    @Synchronized
    fun pause(context: Context, appId: Int) {
        restore(context)
        val item = all.value[appId]?.takeIf { it.running } ?: return
        if (active == appId) stop()
        all.update { it + (appId to item.copy(step = Download.Step.PAUSED, speed = 0, error = null)) }
        save(context)
        wake(context)
    }

    @Synchronized
    fun resume(context: Context, appId: Int) {
        restore(context)
        val item = all.value[appId]?.takeIf { it.step == Download.Step.PAUSED || it.step == Download.Step.FAILED } ?: return
        all.update { it + (appId to item.copy(step = Download.Step.WAITING, error = null)) }
        save(context)
        wake(context)
    }

    /** Takes a game out of the queue; with [delete], what was fetched of a game that is not installed goes too. */
    @Synchronized
    fun cancel(context: Context, appId: Int, delete: Boolean = false) {
        restore(context)
        if (active == appId) stop()
        val had = all.value[appId]?.had == true
        all.update { it - appId }
        save(context)
        if (delete) {
            val previous = ending
            val app = context.applicationContext
            ending = scope.launch {
                withContext(NonCancellable) { previous?.join() }
                runCatching {
                    val library = SteamLibrary(app)
                    library.discard(appId)
                    // a game that was installed has a card, which would lead to nothing now
                    if (had && library.record(appId) == null) SteamPlay(app).removeFromLibrary(GameLibrary(app), appId)
                }.onFailure { Log.w(TAG, "App $appId: its files stayed", it) }
                finished.update { it + 1 }
            }
        }
        wake(context)
    }

    /** Gives way to a game that is about to start. Nothing is lost: what was running stays in line. */
    @Synchronized
    fun hold(context: Context) {
        restore(context)
        held = true
        stop()
        all.update { map -> map.mapValues { (_, item) -> if (item.running) item.copy(step = Download.Step.WAITING, speed = 0) else item } }
        save(context)
    }

    @Synchronized
    fun release(context: Context) {
        restore(context)
        held = false
        wake(context)
    }

    /** Empties the queue, as on signing out; what was fetched stays. */
    @Synchronized
    fun cancelAll(context: Context) {
        restore(context)
        stop()
        all.value = emptyMap()
        save(context)
    }

    private fun stop() {
        worker?.let {
            it.cancel()
            ending = it
        }
        worker = null
        active = null
    }

    @Synchronized
    fun dismiss(context: Context, appId: Int) {
        all.update { map -> if (map[appId]?.running == false) map - appId else map }
        save(context)
    }

    private fun set(appId: Int, change: (Download) -> Download) = all.update { map -> map[appId]?.let { map + (appId to change(it)) } ?: map }

    /** As [set], but only while this worker is still the one for the game: a paused one is left as it is. */
    private fun CoroutineScope.report(appId: Int, change: (Download) -> Download) = synchronized(SteamDownloads) {
        ensureActive()
        set(appId, change)
    }

    @Synchronized
    private fun run(context: Context) {
        if (worker?.isActive == true) return
        val previous = ending
        worker = scope.launch {
            // even a worker that is stopped meanwhile does not end before what it waits for, so the line stays whole
            withContext(NonCancellable) { previous?.join() }
            while (true) {
                val next = synchronized(SteamDownloads) {
                    ensureActive()
                    val found = if (held) null else all.value.values.firstOrNull { it.running }
                    active = found?.appId
                    if (found == null) worker = null
                    found
                } ?: break
                work(context, next.appId)
                synchronized(SteamDownloads) {
                    ensureActive()
                    active = null
                    save(context)
                }
            }
        }
    }

    /** One game, with as many new tries as a poor connection needs. */
    private suspend fun CoroutineScope.work(context: Context, appId: Int) {
        var tries = 0
        var reached = 0L
        while (true) {
            val wanted = all.value[appId] ?: return
            try {
                val note = install(context, wanted)
                val record = SteamLibrary(context).record(appId)
                report(appId) { it.copy(step = Download.Step.DONE, progress = 1f, speed = 0, note = note, error = null, record = record) }
                finished.update { it + 1 }
                SteamDownloadService.tell(context, appId, wanted.name, note ?: "Installed")
                return
            } catch (e: Exception) {
                // stopped on purpose; any other "cancellation" from inside the library is a failure like the rest
                if (e is CancellationException) ensureActive()
                Log.e(TAG, "App $appId could not be installed", e)
                val now = all.value[appId]?.done ?: 0
                if (now > reached) tries = 0
                reached = maxOf(reached, now)
                val hopeless = e is SteamRefused || e is SignInNeeded || e is IllegalArgumentException || e is IllegalStateException
                if (hopeless || tries >= WAITS.size) {
                    val why = e.message ?: e.javaClass.simpleName
                    report(appId) { it.copy(step = Download.Step.FAILED, speed = 0, error = why) }
                    SteamDownloadService.tell(context, appId, wanted.name, "Did not finish. $why")
                    return
                }
                report(appId) { it.copy(step = Download.Step.OFFLINE, speed = 0, error = e.message) }
                synchronized(SteamDownloads) { save(context) }
                delay(WAITS[tries++])
                val network = context.getSystemService(ConnectivityManager::class.java)
                while (network.activeNetwork == null) delay(3_000)
            }
        }
    }

    private fun CoroutineScope.step(appId: Int, step: Download.Step, progress: Float? = null) =
        report(appId) { it.copy(step = step, progress = progress, error = null) }

    /** Returns what there is to say about it afterwards. */
    private suspend fun CoroutineScope.install(context: Context, wanted: Download): String? {
        val id = wanted.appId
        val library = SteamLibrary(context)
        val session = SteamSession.get(context)

        if (!library.files.ready()) {
            step(id, Download.Step.CLIENT, 0f)
            runInterruptible(Dispatchers.IO) { library.files.install({ step(id, Download.Step.CLIENT, it) }, { Thread.currentThread().isInterrupted }) }
        }

        step(id, Download.Step.ASKING)
        val (listed, owners) = library.current(id)
        val record = library.record(id)
        val wish = wanted.branch ?: record?.branch ?: PUBLIC
        require(listed.offers(wish)) { "Steam does not offer this version any more" }
        val app = listed.onBranch(wish)
        val folderName = requireNotNull(app.installFolder()) { "Steam names no folder for this game" }
        // the DLC asked for, and what is installed already stays
        val extra = (wanted.dlc ?: emptySet()) + record?.dlc.orEmpty()
        // the language asked for, else the one the game is in, else the player's; a game that does not offer it comes in English
        val language = app.gameLanguage(wanted.language ?: record?.language ?: SteamLanguages.preferred(context))
        val depots = app.depots(language, extra).filter { it.manifest != 0L }
        require(depots.isNotEmpty()) { "Steam lists nothing to download for Windows in this version" }
        val folder = library.place(folderName, wanted.base)

        val needed = app.diskBytes(language, extra)
        // what is there from an earlier try is not asked for again; files are made at full length before they are filled
        val present = onDisk(folder)
        val free = StatFs(folder.path).availableBytes
        check(needed - present < free - SPARE) { "Not enough room: about ${size(needed - present + SPARE)} must be free" }

        if (record != null) report(id) { it.copy(had = true) }

        // no record while the files change: a half-updated game must not look installed. Until the first change, as while
        // a check only reads, the game stays as it was
        val changing: () -> Unit = {
            report(id) { it.copy(changed = true) }
            library.forgetRecord(id)
            synchronized(SteamDownloads) { save(context) }
            finished.update { it + 1 }
        }

        val result = session.withClient { client, _ -> fetch(client, wanted, folder, depots, record, app.branch, changing) }

        step(id, Download.Step.FINISHING)
        val installed = ArrayList<Pair<SteamDepot, InstalledDepot>>()
        val custom = ArrayList<String>()
        for ((depot, manifest) in result.depots) {
            installed.add(depot to InstalledDepot(depot.id, manifest.manifestGID, manifest.totalUncompressedSize, depot.dlc))
            manifest.files.filter { it.flags.contains(EDepotFileFlag.CustomExecutable) && !it.flags.contains(EDepotFileFlag.Directory) }
                .mapTo(custom) { it.fileName }
        }

        val saved = requireNotNull(session.account.read()) { "signed out during the download" }
        val (borrowed, own) = installed.partition { it.first.fromApp != null }
        // depots taken from another app are recorded as that app's, as Valve's client does it
        for ((ownerId, list) in borrowed.groupBy { it.first.fromApp!! }) {
            val owner = owners[ownerId] ?: continue
            val merged = (library.record(ownerId)?.depots.orEmpty() + list.map { it.second }).associateBy { it.id }.values.toList()
            library.writeRecord(
                ownerId,
                SteamData.manifest(ownerId, owner.name, owner.installFolder() ?: folderName, owner.buildId, saved.steamId, merged, language = language),
            )
        }
        library.writeRecord(
            id,
            SteamData.manifest(
                id, app.name, folderName, app.buildId, saved.steamId, own.map { it.second },
                shared = borrowed.map { it.first.id to it.first.fromApp!! }, customFiles = custom, language = language, branch = app.branch,
            ),
        )
        val carded = SteamPlay(context).addToLibrary(GameLibrary(context), app)
        if (wanted.verify) SteamVerified.save(context, id, app.buildId, result.checkedFiles, result.repairedFiles)

        return when {
            !carded -> "Installed, but Orion found no program to start in the game's folder. Add it with Add game."

            wanted.verify && result.repairedFiles == 0 -> "Verified: all ${result.checkedFiles} files are correct"
            wanted.verify -> "Verified: ${result.repairedFiles} of ${result.checkedFiles} files put right (${size(result.fetchedBytes)})"
            record != null && !record.branch.equals(app.branch, true) -> "Now on " + versionName(app.branch)
            record != null && record.buildId < app.buildId -> "Updated"
            else -> null
        }
    }

    /** Runs the fetch and tells the screens how far it is. */
    private suspend fun fetch(
        client: SteamClient, wanted: Download, folder: File, depots: List<SteamDepot>, record: SteamData.Record?, branch: String, changing: () -> Unit,
    ): SteamFetch.Result = coroutineScope {
        val id = wanted.appId
        val fetch = SteamFetch(client, id, folder, depots, wanted.verify, record?.depots?.associate { it.id to it.manifest }.orEmpty(), changing, branch,
            listed = { found -> set(id) { it.copy(warning = AntiCheat.warning(found)) } })
        val teller = launch {
            // the speed over the last few seconds
            val seen = ArrayDeque<Triple<Long, Long, Long>>()
            while (true) {
                delay(500)
                val now = fetch.progress
                if (now.total == 0L) continue
                val present = now.present.get()
                seen.addLast(Triple(System.nanoTime(), now.network.get(), present))
                if (seen.size > 8) seen.removeFirst()
                val (then, had, wrote) = seen.first()
                val (at, has, wrote2) = seen.last()
                val speed = if (at > then) ((has - had) * 1e9 / (at - then)).toLong() else 0
                // the time left goes by what is written, which is what the bar counts; the network carries less when Steam compresses
                val pace = if (at > then) ((wrote2 - wrote) * 1e9 / (at - then)).toLong() else 0
                val left = if (pace > 0 && now.total > present) (now.total - present) / pace else 0
                report(id) {
                    when {
                        // what a check has proven so far is not all there is: the count of before stands until it is overtaken
                        now.checking -> it.copy(
                            step = Download.Step.CHECKING, progress = fraction(now.checked.get(), now.toCheck), speed = 0,
                            done = maxOf(present, it.done), total = now.total, error = null,
                        )
                        present >= now.total -> it.copy(step = Download.Step.FINISHING, progress = 1f, speed = 0, done = present, total = now.total)
                        else -> it.copy(step = Download.Step.GAME, progress = fraction(present, now.total), speed = speed, secondsLeft = left, done = present, total = now.total, error = null)
                    }
                }
            }
        }
        val began = System.nanoTime()
        try {
            fetch.run().also {
                val seconds = (System.nanoTime() - began) / 1e9
                val network = fetch.progress.network.get()
                Log.i(TAG, "App $id: ${it.checkedFiles} files looked at, ${it.repairedFiles} fetched for; $network bytes from Steam in ${seconds.toInt()} s (${speed((network / seconds).toLong())})")
            }
        } finally {
            teller.cancel()
        }
    }

    private fun fraction(part: Long, whole: Long) = if (whole <= 0) null else (part.toDouble() / whole).toFloat().coerceIn(0f, 1f)

    /** The room a folder's files really take. */
    private fun onDisk(folder: File): Long = folder.walkTopDown().filter { it.isFile }
        .sumOf { file -> runCatching { Os.stat(file.path).st_blocks * 512 }.getOrDefault(0L) }

    fun uninstall(context: Context, appId: Int) {
        val library = SteamLibrary(context)
        SteamPlay(context).removeFromLibrary(GameLibrary(context), appId)
        library.uninstall(appId)
        SteamCloudSaves.forget(context, appId)
        dismiss(context, appId)
    }

    /** What a branch is called on screen. */
    fun versionName(branch: String): String = if (branch.equals(PUBLIC, true)) "the default version" else branch

    fun size(bytes: Long): String = when {
        bytes <= 0 -> "Size not listed"
        bytes < 1_000_000 -> "${maxOf(1, bytes / 1000)} KB"
        bytes < 1_000_000_000 -> "${bytes / 1_000_000} MB"
        else -> "%.1f GB".format(bytes / 1e9)
    }

    /** "about 28 min left"; seconds are only worth saying when it is nearly done. */
    fun timeLeft(seconds: Long, short: Boolean = false): String {
        val (about, left) = if (short) "" to "" else "about " to " left"
        return when {
            seconds < 60 -> if (short) "<1 min" else "under a minute left"
            seconds < 3600 -> "$about${(seconds + 30) / 60} min$left"
            else -> "$about${seconds / 3600} h ${(seconds % 3600 + 30) / 60 % 60} min$left"
        }
    }

    fun speed(bytes: Long): String = if (bytes >= 1_000_000) "%.1f MB/s".format(bytes / 1e6) else "${bytes / 1000} KB/s"

    private const val TAG = "SteamDownloads"
    private const val SPARE = 500L * 1024 * 1024
    /** How long to wait before each new try after a failure that may pass. */
    private val WAITS = longArrayOf(3_000, 6_000, 12_000, 30_000, 60_000, 60_000, 120_000, 120_000)
}
