package com.orion.emu.gog

import android.content.Context
import android.os.LocaleList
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

/** A GOG game that is on the phone. */
data class GogInstall(
    val product: String, val title: String, val path: String, val buildId: String, val version: String, val language: String,
    /** The game's program, relative to [path]. */
    val program: String?, val finished: Boolean,
    /** The extra content (DLC, by product id) that is part of the install: an update or a repair brings it along. */
    val extras: Set<String> = emptySet(),
)

/** Where one GOG download stands. */
data class GogDownload(
    val product: String, val name: String, val step: Step, val done: Long = 0, val total: Long = 0, val speed: Long = 0, val message: String? = null,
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
 * GOG installs: plans them, runs them on a thread of their own in the app's scope (a foreground service keeps the phone awake), says how
 * far each stands, and when one is whole gives the game its card in the library. What is installed is an ordinary game from then on.
 */
object GogDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val flags = ConcurrentHashMap<String, AtomicBoolean>()
    private val running = MutableStateFlow<Map<String, GogDownload>>(emptyMap())
    private val recorded = MutableStateFlow<Map<String, GogInstall>?>(null)

    val state: StateFlow<Map<String, GogDownload>> get() = running

    /** What is on the phone, by product id. */
    fun installs(context: Context): StateFlow<Map<String, GogInstall>> {
        if (recorded.value == null) recorded.value = read(context)
        @Suppress("UNCHECKED_CAST")
        return recorded as StateFlow<Map<String, GogInstall>>
    }

    private fun file(context: Context) = File(context.applicationContext.filesDir, "gog/installs.json")

    private fun read(context: Context): Map<String, GogInstall> = runCatching {
        val array = JSONObject(file(context).readText()).getJSONArray("installs")
        (0 until array.length()).map { array.getJSONObject(it) }.associate { o ->
            o.getString("product") to GogInstall(
                o.getString("product"), o.getString("title"), o.getString("path"), o.optString("build"), o.optString("version"), o.optString("language"),
                o.optString("program").ifEmpty { null }, o.optBoolean("finished", true),
                o.optJSONArray("extras")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { s -> s.isNotEmpty() } }.toSet() }.orEmpty(),
            )
        }
    }.getOrDefault(emptyMap())

    @Synchronized private fun keep(context: Context, install: GogInstall?, product: String) {
        val next = (recorded.value ?: read(context)).toMutableMap()
        if (install == null) next.remove(product) else next[product] = install
        recorded.value = next
        val array = JSONArray()
        next.values.forEach {
            array.put(
                JSONObject().put("product", it.product).put("title", it.title).put("path", it.path).put("build", it.buildId).put("version", it.version)
                    .put("language", it.language).put("program", it.program ?: "").put("finished", it.finished).put("extras", JSONArray(it.extras.toList())),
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
    fun base(context: Context): String? = context.applicationContext.getSharedPreferences("gog", Context.MODE_PRIVATE).getString("base", null)

    fun setBase(context: Context, path: String?) = context.applicationContext.getSharedPreferences("gog", Context.MODE_PRIVATE).edit().putString("base", path).apply()

    private fun root(context: Context): File {
        val chosen = base(context)
        return if (chosen != null) File(chosen) else File(context.applicationContext.filesDir, "gog/games")
    }

    private fun update(product: String, change: (GogDownload) -> GogDownload) {
        running.value = running.value.toMutableMap().also { map -> map[product]?.let { map[product] = change(it) } }
    }

    private fun put(download: GogDownload) {
        running.value = running.value + (download.product to download)
    }

    /** The languages the phone prefers, as BCP 47 tags, first first. */
    fun preferredLanguages(): List<String> {
        val list = LocaleList.getDefault()
        return (0 until list.size()).map { list[it].toLanguageTag() }
    }

    /**
     * Begins (or goes on with) the install of a game. Downloads take turns: this one waits for the ones asked for before it. The plan is
     * read first, then the files come; a connection that drops is waited for and tried again by itself, from where it stopped. With [verify]
     * the files of a game that is already installed are checked against GOG's list and only what changed or is damaged is fetched: an
     * update to a newer build, or a repair. [extras] sets the extra content (DLC) that is part of the install.
     */
    fun start(
        context: Context, product: String, title: String, language: String? = null, verify: Boolean = false, extras: Set<String>? = null, resumed: Boolean = false,
    ) {
        val app = context.applicationContext
        if (jobs[product]?.isActive == true) return
        val flag = AtomicBoolean(false)
        flags[product] = flag
        put(GogDownload(product, title, GogDownload.Step.WAITING, resumed = resumed))
        remember(app, Queued(product, title, language, verify, extras, paused = false))
        GogDownloadService.start(app)
        jobs[product] = scope.launch {
            try {
                StoreQueue.gate.withLock {
                    if (flag.get()) throw GogCancelled()
                    StoreQueue.retrying(
                        verify, done = { running.value[product]?.done ?: 0 }, stopped = { flag.get() }, stop = { GogCancelled() },
                        hopeless = { e -> e is GogCancelled || e is GogSignedOut || e is GogContentException || e is GogHttpException && !retryable(e.status) },
                        offline = { e ->
                            val before = running.value[product]
                            put(GogDownload(product, title, GogDownload.Step.OFFLINE, before?.done ?: 0, before?.total ?: 0, message = e.message))
                        },
                        network = { StoreQueue.waitForNetwork(app) { flag.get() } },
                    ) { again, began -> attempt(app, product, title, language, again, verify, extras, flag, began) }
                }
            } catch (e: GogCancelled) {
                paused(product, title)
                remember(app, Queued(product, title, language, verify, extras, paused = true))
            } catch (e: kotlinx.coroutines.CancellationException) {
                paused(product, title)
                remember(app, Queued(product, title, language, verify, extras, paused = true))
                throw e
            } catch (e: Exception) {
                val why = if (e is GogSignedOut) "Sign in to GOG again on the GOG page." else e.message ?: "The download failed"
                put(GogDownload(product, title, GogDownload.Step.FAILED, message = why))
                forget(app, product)
                GogDownloadService.tell(app, product, title, why)
            }
        }
    }

    /** Stopped, and saying how far it had come. */
    private fun paused(product: String, title: String) {
        val was = running.value[product]
        put(was?.copy(step = GogDownload.Step.PAUSED, speed = 0, secondsLeft = 0, message = null, resumed = false) ?: GogDownload(product, title, GogDownload.Step.PAUSED))
    }

    private fun retryable(status: Int) = status == 408 || status == 425 || status == 429 || status >= 500

    /** One try at the install: the plan, the room, the files, the card. [began] is told when the files are first touched. */
    private suspend fun attempt(
        app: Context, product: String, title: String, language: String?, verify: Boolean, asked: Boolean, extras: Set<String>?, flag: AtomicBoolean, began: () -> Unit,
    ) {
        update(product) { it.copy(step = GogDownload.Step.PLANNING, message = null, speed = 0, secondsLeft = 0) }
        val session = GogSession(GogAccount(app))
        val installer = GogInstaller(session)
        // extra content that is part of the install comes with an update or a repair; [extras] sets it when the person adds some
        val before = (recorded.value ?: read(app))[product]
        val wanted = extras ?: before?.extras.orEmpty()
        val plan = installer.plan(product, title, preferredLanguages(), language, { flag.get() }, wanted)
        val adding = extras != null && before?.finished == true
        // a game that is there (an update, a repair, extra content, one that was begun) goes on in its own folder
        val installed = if (verify || adding || before?.finished == false) before?.path?.let(::File)?.takeIf { it.isDirectory } else null
        val target = installed ?: File(root(app), plan.folder)
        target.mkdirs()
        val room = StatFs(target.path).availableBytes
        val had = before?.takeIf { it.path == target.path && it.buildId == plan.buildId && !it.finished }
        val needed = plan.totalBytes + plan.totalBytes / 50 + (256L shl 20)
        if (room < needed && had == null && installed == null) throw StoreQueue.Hopeless("Not enough space: the game needs ${size(needed)} and ${size(room)} is free.")
        keep(app, GogInstall(product, title, target.path, plan.buildId, plan.version, plan.language, null, false, wanted), product)
        val pace = StoreQueue.Pace()
        put(GogDownload(product, title, GogDownload.Step.DOWNLOADING, 0, plan.totalBytes))
        began()
        val result = installer.install(plan, target, progress = { done ->
            pace.feed(done, plan.totalBytes, System.nanoTime())
            update(product) { it.copy(step = GogDownload.Step.DOWNLOADING, done = done, total = plan.totalBytes, speed = pace.speed, secondsLeft = pace.left, message = null) }
        }, cancelled = { flag.get() }, verify = verify, checking = { checked, total ->
            pace.reset()
            update(product) { it.copy(step = GogDownload.Step.CHECKING, checked = checked, toCheck = total, done = 0, total = plan.totalBytes, speed = 0, secondsLeft = 0, message = null) }
        })
        // a check that was cut short and went on says no more than that it is installed: its count would be of the last try only
        val verdict = if (verify) StoreFiles.verdict(asked, result, ::size) else null
        update(product) { it.copy(step = GogDownload.Step.FINISHING, speed = 0, secondsLeft = 0) }
        val program = finish(app, plan, target)
        keep(app, GogInstall(product, title, target.path, plan.buildId, plan.version, plan.language, program, true, wanted), product)
        put(GogDownload(product, title, GogDownload.Step.DONE, plan.totalBytes, plan.totalBytes, message = verdict))
        forget(app, product)
        GogDownloadService.tell(app, product, title, verdict ?: "Installed")
    }

    // ---- the written queue: what was running when the app was closed goes on by itself, what was paused stays paused ----

    private class Queued(val product: String, val title: String, val language: String?, val verify: Boolean, val extras: Set<String>?, val paused: Boolean)

    private fun queueFile(context: Context) = File(context.applicationContext.filesDir, "gog/queue.json")

    private fun readQueue(context: Context): List<Queued> = runCatching {
        val array = JSONArray(queueFile(context).readText())
        (0 until array.length()).map { array.getJSONObject(it) }.map {
            Queued(
                it.getString("product"), it.getString("title"), it.optString("language").ifEmpty { null }, it.optBoolean("verify"),
                it.optJSONArray("extras")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { s -> s.isNotEmpty() } }.toSet() }, it.optBoolean("paused"),
            )
        }
    }.getOrDefault(emptyList())

    @Synchronized private fun writeQueue(context: Context, list: List<Queued>) {
        val f = queueFile(context)
        if (list.isEmpty()) { f.delete(); return }
        f.parentFile?.mkdirs()
        val array = JSONArray()
        list.forEach { q ->
            array.put(
                JSONObject().put("product", q.product).put("title", q.title).put("language", q.language ?: "").put("verify", q.verify).put("paused", q.paused)
                    .apply { q.extras?.let { put("extras", JSONArray(it.toList())) } },
            )
        }
        val part = File(f.path + ".part")
        part.writeText(array.toString())
        f.delete()
        part.renameTo(f)
    }

    private fun remember(context: Context, q: Queued) = writeQueue(context, readQueue(context).filter { it.product != q.product } + q)

    private fun forget(context: Context, product: String) = writeQueue(context, readQueue(context).filter { it.product != product })

    private var restored = false

    /** Once in the life of the app: what was running when it was closed goes on, and what was paused shows as paused. */
    @Synchronized fun restore(context: Context) {
        if (restored) return
        restored = true
        val app = context.applicationContext
        for (q in readQueue(app)) {
            if (q.paused) put(GogDownload(q.product, q.title, GogDownload.Step.PAUSED)) else start(app, q.product, q.title, q.language, q.verify, q.extras, resumed = true)
        }
    }

    /** Gives the game its card: the program is the one the game's own info file names. Returns the program's path under the game's folder. */
    private suspend fun finish(app: Context, plan: GogPlan, target: File): String? {
        val info = File(target, "goggame-${plan.product}.info")
        val task = info.takeIf { it.isFile }?.let { GogContent.playTask(it.readText()) } ?: throw IOException("The game's files name no program to start. Its folder is ${target.path}: add the program from there.")
        val program = onDisk(target, task.path)
        if (!program.isFile) throw IOException("The game's program (${task.path}) is not among its files.")
        val games = GameLibrary(app)
        if (games.games().none { it.program?.canonicalPath == program.canonicalPath }) {
            games.add(program, plan.title, PeHeader.read(program), ContainerChoice.Automatic, task.arguments, Store.GOG, Store.pendingId(Store.GOG, plan.product))
        }
        return task.path
    }

    /** The file a Windows path names, whatever the case of its letters. */
    private fun onDisk(folder: File, relative: String): File {
        var at = folder
        for (part in relative.split('/')) at = File(at, at.list()?.firstOrNull { it.equals(part, ignoreCase = true) } ?: part)
        return at
    }

    /** Stops a download; the files stay, so that a later install goes on from them. */
    fun pause(product: String) {
        flags[product]?.set(true)
        if (running.value[product]?.step.let { it == GogDownload.Step.WAITING || it == GogDownload.Step.OFFLINE }) jobs[product]?.cancel()
    }

    /** Updates stored install paths when a game is moved between internal storage, SD card, USB OTG, or Drive C. */
    fun relocateIfAt(context: Context, from: File, to: File) {
        val fromPath = runCatching { from.canonicalPath }.getOrDefault(from.absolutePath)
        val current = (recorded.value ?: read(context)).values.filter {
            runCatching { File(it.path).canonicalPath }.getOrDefault(File(it.path).absolutePath) == fromPath
        }
        current.forEach { keep(context, it.copy(path = to.absolutePath), it.product) }
    }

    /** Takes the game off the phone: its files and its card. */
    fun uninstall(context: Context, product: String, done: () -> Unit = {}) {
        val app = context.applicationContext
        pause(product)
        val install = (recorded.value ?: read(app))[product]
        scope.launch {
            jobs[product]?.join()
            if (install != null) {
                val games = GameLibrary(app)
                val folder = File(install.path).canonicalPath + File.separator
                games.games().filter { it.program?.canonicalPath?.startsWith(folder) == true }.forEach(games::remove)
                SafeFiles.delete(File(install.path))
            }
            forget(app, product)
            keep(app, null, product)
            running.value = running.value - product
            android.os.Handler(android.os.Looper.getMainLooper()).post(done)
        }
    }

    fun clear(product: String) {
        running.value = running.value - product
    }

    fun size(bytes: Long): String = com.orion.emu.steam.SteamDownloads.size(bytes)

    fun speed(bytesPerSecond: Long): String = com.orion.emu.steam.SteamDownloads.speed(bytesPerSecond)
}
