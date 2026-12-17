package com.orion.emu.epic

import android.content.Context
import android.os.StatFs
import com.orion.emu.library.ContainerChoice
import com.orion.emu.library.GameLibrary
import com.orion.emu.library.PeHeader
import com.orion.emu.library.Store
import com.orion.emu.library.StoreFiles
import com.orion.emu.library.StoreQueue
import com.orion.emu.steam.SafeFiles
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** An Epic game that is on the phone. */
data class EpicInstall(
    val app: String, val title: String, val path: String, val build: String, val manifestHash: String,
    /** The game's program, relative to [path]. */
    val program: String?, val finished: Boolean, val antiCheat: String? = null,
)

/** Where one Epic download stands. */
data class EpicDownload(
    val app: String, val name: String, val step: Step, val done: Long = 0, val total: Long = 0, val speed: Long = 0, val message: String? = null,
    /** Seconds left at the pace of the last few seconds; 0 while not known. */
    val secondsLeft: Long = 0,
    /** Read back from the written queue after the app was closed while it ran: it goes on by itself. */
    val resumed: Boolean = false,
    /** While the files are being checked: how many have been looked at, of how many. */
    val checked: Int = 0, val toCheck: Int = 0,
) {
    enum class Step { WAITING, PLANNING, CHECKING, DOWNLOADING, FINISHING, OFFLINE, DONE, FAILED, PAUSED }

    /** Being worked on, or about to be without anyone having to ask (waiting its turn or for the network too). */
    val running get() = step == Step.WAITING || step == Step.PLANNING || step == Step.CHECKING || step == Step.DOWNLOADING || step == Step.FINISHING || step == Step.OFFLINE
    val progress: Float? get() = if (step == Step.CHECKING) (if (toCheck > 0) (checked.toFloat() / toCheck).coerceIn(0f, 1f) else null) else if ((step == Step.DOWNLOADING || step == Step.PAUSED || step == Step.OFFLINE) && total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else null
}

/**
 * Epic installs: plans them, runs them on a thread of their own in the app's scope (a foreground service keeps the phone awake), says how
 * far each stands, and when one is whole gives the game its card in the library. What is installed is an ordinary game from then on.
 */
object EpicDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val flags = ConcurrentHashMap<String, AtomicBoolean>()
    private val running = MutableStateFlow<Map<String, EpicDownload>>(emptyMap())
    private val recorded = MutableStateFlow<Map<String, EpicInstall>?>(null)

    val state: StateFlow<Map<String, EpicDownload>> get() = running

    /** What is on the phone, by app name. */
    fun installs(context: Context): StateFlow<Map<String, EpicInstall>> {
        if (recorded.value == null) recorded.value = read(context)
        @Suppress("UNCHECKED_CAST")
        return recorded as StateFlow<Map<String, EpicInstall>>
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, "epic/installs.json")

    private fun read(context: Context): Map<String, EpicInstall> = runCatching {
        val array = JSONObject(file(context).readText()).getJSONArray("installs")
        (0 until array.length()).map { array.getJSONObject(it) }.associate { o ->
            o.getString("app") to EpicInstall(
                o.getString("app"), o.getString("title"), o.getString("path"), o.optString("build"), o.optString("hash"),
                o.optString("program").ifEmpty { null }, o.optBoolean("finished", true), o.optString("antiCheat").ifEmpty { null },
            )
        }
    }.getOrDefault(emptyMap())

    @Synchronized private fun keep(context: Context, install: EpicInstall?, app: String) {
        val next = (recorded.value ?: read(context)).toMutableMap()
        if (install == null) next.remove(app) else next[app] = install
        recorded.value = next
        val array = JSONArray()
        next.values.forEach {
            array.put(
                JSONObject().put("app", it.app).put("title", it.title).put("path", it.path).put("build", it.build).put("hash", it.manifestHash)
                    .put("program", it.program ?: "").put("finished", it.finished).put("antiCheat", it.antiCheat ?: ""),
            )
        }
        val f = file(context)
        f.parentFile?.mkdirs()
        val part = File(f.path + ".part")
        part.writeText(JSONObject().put("version", 1).put("installs", array).toString())
        f.delete()
        part.renameTo(f)
    }

    /** The folder new games go under, as last chosen; null for Orion's own storage. */
    fun base(context: Context): String? = context.applicationContext.getSharedPreferences("epic", Context.MODE_PRIVATE).getString("base", null)

    fun setBase(context: Context, path: String?) = context.applicationContext.getSharedPreferences("epic", Context.MODE_PRIVATE).edit().putString("base", path).apply()

    private fun root(context: Context): File {
        val chosen = base(context)
        return if (chosen != null) File(chosen) else File(context.applicationContext.filesDir, "epic/games")
    }

    private fun update(app: String, change: (EpicDownload) -> EpicDownload) {
        running.value = running.value.toMutableMap().also { map -> map[app]?.let { map[app] = change(it) } }
    }

    private fun put(download: EpicDownload) {
        running.value = running.value + (download.app to download)
    }

    /**
     * Begins (or goes on with) the install of a game. Downloads take turns: this one waits for the ones asked for before it. The plan is
     * read first, then the files come; a connection that drops is waited for and tried again by itself, from where it stopped. With [verify]
     * the files of a game that is already installed are checked against Epic's list and only what changed or is damaged is fetched: an
     * update to a newer build, or a repair. With [into] the files go into that folder (extra content goes into its game's).
     */
    fun start(context: Context, item: EpicItem, verify: Boolean = false, into: String? = null, resumed: Boolean = false) {
        val applicationContext = context.applicationContext
        val app = item.id
        val title = item.title ?: app
        if (jobs[app]?.isActive == true) return
        val flag = AtomicBoolean(false)
        flags[app] = flag
        put(EpicDownload(app, title, EpicDownload.Step.WAITING, resumed = resumed))
        remember(applicationContext, app, verify, into, paused = false)
        EpicDownloadService.start(applicationContext)
        jobs[app] = scope.launch {
            try {
                StoreQueue.gate.withLock {
                    if (flag.get()) throw EpicCancelled()
                    StoreQueue.retrying(
                        verify, done = { running.value[app]?.done ?: 0 }, stopped = { flag.get() }, stop = { EpicCancelled() },
                        hopeless = { e -> e is EpicCancelled || e is EpicSignedOut || e is EpicContentException || e is EpicManifestException || e is EpicHttpException && !retryable(e.status) },
                        offline = { e ->
                            val before = running.value[app]
                            put(EpicDownload(app, title, EpicDownload.Step.OFFLINE, before?.done ?: 0, before?.total ?: 0, message = e.message))
                        },
                        network = { StoreQueue.waitForNetwork(applicationContext) { flag.get() } },
                    ) { again, began -> attempt(applicationContext, item, again, verify, into, flag, began) }
                }
            } catch (e: EpicCancelled) {
                paused(app, title)
                remember(applicationContext, app, verify, into, paused = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                paused(app, title)
                remember(applicationContext, app, verify, into, paused = true)
                throw e
            } catch (e: Exception) {
                val why = if (e is EpicSignedOut) "Sign in to Epic again on the Epic page." else e.message ?: "The download failed"
                put(EpicDownload(app, title, EpicDownload.Step.FAILED, message = why))
                forget(applicationContext, app)
                EpicDownloadService.tell(applicationContext, app, title, why)
            }
        }
    }

    /** Stopped, and saying how far it had come. */
    private fun paused(app: String, title: String) {
        val was = running.value[app]
        put(was?.copy(step = EpicDownload.Step.PAUSED, speed = 0, secondsLeft = 0, message = null, resumed = false) ?: EpicDownload(app, title, EpicDownload.Step.PAUSED))
    }

    private fun retryable(status: Int) = status == 408 || status == 425 || status == 429 || status >= 500

    /** One try at the install: the plan, the room, the files, the card. [began] is told when the files are first touched. */
    private suspend fun attempt(applicationContext: Context, item: EpicItem, verify: Boolean, asked: Boolean, into: String?, flag: AtomicBoolean, began: () -> Unit) {
        val app = item.id
        val title = item.title ?: app
        update(app) { it.copy(step = EpicDownload.Step.PLANNING, message = null, speed = 0, secondsLeft = 0) }
        val session = EpicSession(EpicAccount(applicationContext))
        val installer = EpicInstaller(session)
        val plan = installer.plan(app, item.namespace, item.catalogItemId, title, item.folderName) { flag.get() }
        val before = (recorded.value ?: read(applicationContext))[app]
        // a game that is there (an update, a repair, one that was begun, one whose card was removed) goes on in its own folder
        val installed = if (before != null) before.path?.let(::File)?.takeIf { it.isDirectory } else null
        val target = into?.let(::File) ?: installed ?: File(root(applicationContext), plan.folder)
        target.mkdirs()
        val room = StatFs(target.path).availableBytes
        val had = before?.takeIf { it.path == target.path && it.manifestHash == plan.manifestHash && !it.finished }
        val needed = plan.totalBytes + plan.totalBytes / 50 + (256L shl 20)
        if (room < needed && had == null && installed == null) throw StoreQueue.Hopeless("Not enough space: the game needs ${size(needed)} and ${size(room)} is free.")
        keep(applicationContext, EpicInstall(app, title, target.path, plan.buildVersion, plan.manifestHash, null, false, plan.antiCheat), app)
        val pace = StoreQueue.Pace()
        put(EpicDownload(app, title, EpicDownload.Step.DOWNLOADING, 0, plan.totalBytes))
        began()
        val result = installer.install(plan, target, progress = { done ->
            pace.feed(done, plan.totalBytes, System.nanoTime())
            update(app) { it.copy(step = EpicDownload.Step.DOWNLOADING, done = done, total = plan.totalBytes, speed = pace.speed, secondsLeft = pace.left, message = null) }
        }, cancelled = { flag.get() }, verify = verify, checking = { checked, total ->
            pace.reset()
            update(app) { it.copy(step = EpicDownload.Step.CHECKING, checked = checked, toCheck = total, done = 0, total = plan.totalBytes, speed = 0, secondsLeft = 0, message = null) }
        })
        // a check that was cut short and went on says no more than that it is installed: its count would be of the last try only
        val verdict = if (verify) StoreFiles.verdict(asked, result, ::size) else null
        update(app) { it.copy(step = EpicDownload.Step.FINISHING, speed = 0, secondsLeft = 0) }
        // extra content is laid over its game's folder and gives no card of its own
        val program = if (into != null) null else finish(applicationContext, plan, item, session, target)
        keep(applicationContext, EpicInstall(app, title, target.path, plan.buildVersion, plan.manifestHash, program, true, plan.antiCheat), app)
        put(EpicDownload(app, title, EpicDownload.Step.DONE, plan.totalBytes, plan.totalBytes, message = verdict))
        forget(applicationContext, app)
        EpicDownloadService.tell(applicationContext, app, title, verdict ?: "Installed")
    }

    // ---- the written queue: what was running when the app was closed goes on by itself, what was paused stays paused ----

    private class Queued(val app: String, val verify: Boolean, val into: String?, val paused: Boolean)

    private fun queueFile(context: Context) = File(context.applicationContext.filesDir, "epic/queue.json")

    private fun readQueue(context: Context): List<Queued> = runCatching {
        val array = JSONArray(queueFile(context).readText())
        (0 until array.length()).map { array.getJSONObject(it) }.map { Queued(it.getString("app"), it.optBoolean("verify"), it.optString("into").ifEmpty { null }, it.optBoolean("paused")) }
    }.getOrDefault(emptyList())

    @Synchronized private fun writeQueue(context: Context, list: List<Queued>) {
        val f = queueFile(context)
        if (list.isEmpty()) { f.delete(); return }
        f.parentFile?.mkdirs()
        val array = JSONArray()
        list.forEach { array.put(JSONObject().put("app", it.app).put("verify", it.verify).put("into", it.into ?: "").put("paused", it.paused)) }
        val part = File(f.path + ".part")
        part.writeText(array.toString())
        f.delete()
        part.renameTo(f)
    }

    private fun remember(context: Context, app: String, verify: Boolean, into: String?, paused: Boolean) =
        writeQueue(context, readQueue(context).filter { it.app != app } + Queued(app, verify, into, paused))

    private fun forget(context: Context, app: String) = writeQueue(context, readQueue(context).filter { it.app != app })

    private var restored = false

    /** Once in the life of the app: what was running when it was closed goes on, and what was paused shows as paused. */
    @Synchronized fun restore(context: Context) {
        if (restored) return
        restored = true
        val applicationContext = context.applicationContext
        val queued = readQueue(applicationContext)
        if (queued.isEmpty()) return
        val items = EpicLibrary(applicationContext, EpicSession(EpicAccount(applicationContext))).cachedAll().associateBy { it.id }
        for (q in queued) {
            val item = items[q.app]
            if (item == null) { forget(applicationContext, q.app); continue }
            if (q.paused) put(EpicDownload(q.app, item.title ?: q.app, EpicDownload.Step.PAUSED)) else start(applicationContext, item, q.verify, q.into, resumed = true)
        }
    }

    /** The command line a game is started with: what the manifest names, what the catalog adds, then what Epic's own launcher tells a game. */
    fun arguments(plan: EpicPlan, item: EpicItem, accountId: String?): String {
        val parts = ArrayList<String>()
        plan.manifest.launchCommand.trim().takeIf { it.isNotEmpty() }?.let { parts += it }
        item.extraArguments?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += it }
        parts += "-epicapp=${plan.app}"
        parts += "-epicenv=Prod"
        parts += "-EpicPortal"
        if (accountId != null) parts += "-epicuserid=$accountId"
        parts += "-epiclocale=en"
        return parts.joinToString(" ")
    }

    /** Gives the game its card. Returns the program's path under the game's folder. */
    private suspend fun finish(applicationContext: Context, plan: EpicPlan, item: EpicItem, session: EpicSession, target: File): String {
        val path = plan.program ?: throw IOException("Epic names no program for this game. Its folder is ${target.path}: add the program from there.")
        val program = onDisk(target, path)
        if (!program.isFile) throw IOException("The game's program ($path) is not among its files.")
        val games = GameLibrary(applicationContext)
        if (games.games().none { it.program?.canonicalPath == program.canonicalPath }) {
            games.add(program, plan.title, PeHeader.read(program), ContainerChoice.Automatic, arguments(plan, item, session.accountId()), Store.EPIC, Store.pendingId(Store.EPIC, plan.app))
        }
        return path
    }

    /** The file a Windows path names, whatever the case of its letters. */
    private fun onDisk(folder: File, relative: String): File {
        var at = folder
        for (part in relative.split('/')) at = File(at, at.list()?.firstOrNull { it.equals(part, ignoreCase = true) } ?: part)
        return at
    }

    /** Stops a download; the files stay, so that a later install goes on from them. One that is only waiting is stopped at once. */
    fun pause(app: String) {
        flags[app]?.set(true)
        if (running.value[app]?.step.let { it == EpicDownload.Step.WAITING || it == EpicDownload.Step.OFFLINE }) jobs[app]?.cancel()
    }

    /** Updates stored install paths when a game is moved between internal storage, SD card, USB OTG, or Drive C. */
    fun relocateIfAt(context: Context, from: File, to: File) {
        val fromPath = runCatching { from.canonicalPath }.getOrDefault(from.absolutePath)
        val current = (recorded.value ?: read(context)).values.filter {
            runCatching { File(it.path).canonicalPath }.getOrDefault(File(it.path).absolutePath) == fromPath
        }
        current.forEach { keep(context, it.copy(path = to.absolutePath), it.app) }
    }

    /** Takes the game off the phone: its files and its card. */
    fun uninstall(context: Context, app: String, done: () -> Unit = {}) {
        val applicationContext = context.applicationContext
        pause(app)
        val install = (recorded.value ?: read(applicationContext))[app]
        scope.launch {
            jobs[app]?.join()
            if (install != null) {
                val games = GameLibrary(applicationContext)
                val folder = File(install.path).canonicalPath + File.separator
                games.games().filter { it.program?.canonicalPath?.startsWith(folder) == true }.forEach(games::remove)
                SafeFiles.delete(File(install.path))
            }
            if (install != null) {
                // extra content was laid in the game's folder: it goes with it
                (recorded.value ?: read(applicationContext)).values.filter { it.path == install.path && it.app != app }.forEach { keep(applicationContext, null, it.app) }
            }
            forget(applicationContext, app)
            keep(applicationContext, null, app)
            running.value = running.value - app
            android.os.Handler(android.os.Looper.getMainLooper()).post(done)
        }
    }

    fun clear(app: String) {
        running.value = running.value - app
    }

    fun size(bytes: Long): String = com.orion.emu.steam.SteamDownloads.size(bytes)

    fun speed(bytesPerSecond: Long): String = com.orion.emu.steam.SteamDownloads.speed(bytesPerSecond)
}
