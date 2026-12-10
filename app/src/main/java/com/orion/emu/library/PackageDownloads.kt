package com.orion.emu.library

import android.content.Context
import android.net.Uri
import android.util.Log
import com.orion.emu.contents.ContentProfile
import com.orion.emu.core.FileUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.File

/** One package on its way in. */
data class PackageTask(
    val offer: ContentProfile,
    val step: Step = Step.WAITING,
    val done: Long = 0,
    /** 0 while the server has not said. */
    val total: Long = 0,
    /** Bytes a second; 0 while not known. */
    val speed: Long = 0,
    val problem: String? = null,
    /** Unpacked and waiting for a yes, because it writes outside its kind's usual places. */
    val asking: Packages.Unpacked? = null,
) {
    enum class Step { WAITING, DOWNLOADING, UNPACKING, ASKING, FAILED }

    val address: String get() = offer.remoteUrl
    /** A graphics driver, which comes as a zip of its own kind and has no component type. */
    val driver get() = offer.type == null
    val running get() = step == Step.WAITING || step == Step.DOWNLOADING || step == Step.UNPACKING
}

/** Downloads and installs packages, several at once, whatever screen is open. */
object PackageDownloads {
    private const val TAG = "PackageDownloads"
    private const val AT_ONCE = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(AT_ONCE)

    /** Unpacking takes a lot of memory: one at a time. */
    private val unpacking = Mutex()
    private val jobs = HashMap<String, Job>()
    private var swept = false

    private val tasks = MutableStateFlow<Map<String, PackageTask>>(emptyMap())
    val state: StateFlow<Map<String, PackageTask>> = tasks.asStateFlow()

    private val installs = MutableStateFlow(0)
    /** Rises with every package installed. */
    val installed: StateFlow<Int> = installs.asStateFlow()

    private val words = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val said = words.asSharedFlow()

    @Synchronized
    fun start(context: Context, offer: ContentProfile) {
        val app = context.applicationContext
        val address = offer.remoteUrl ?: return
        // a build that is installed already is not downloaded again
        if (offer.type != null && alreadyInstalled(app, offer)) {
            words.tryEmit("${offer.verName} is already installed")
            installs.update { it + 1 }
            return
        }
        if (tasks.value[address]?.let { it.running || it.step == PackageTask.Step.ASKING } == true) return
        val work = File(app.filesDir, "package_work")
        // what an earlier run of the app left half done
        if (!swept) FileUtils.delete(work)
        swept = true
        val folder = File(work, Integer.toHexString(address.hashCode()) + "-" + System.nanoTime())
        put(PackageTask(offer))
        jobs[address] = scope.launch {
            try {
                slots.withPermit { bring(app, offer, folder) }
            } catch (e: CancellationException) {
                FileUtils.delete(folder)
                synchronized(PackageDownloads) { if (address !in jobs) forget(address) }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not add ${offer.verName}", e)
                FileUtils.delete(folder)
                put(PackageTask(offer, PackageTask.Step.FAILED, problem = e.message ?: "That did not work"))
                words.tryEmit("${offer.verName} was not added")
            }
        }
        PackageDownloadService.start(app)
    }

    private suspend fun bring(app: Context, offer: ContentProfile, folder: File) {
        val address = offer.remoteUrl
        val packages = Packages(app)
        if (!folder.mkdirs()) error("There is no room to work in")
        val archive = File(folder, "package")
        val job = kotlin.coroutines.coroutineContext
        var told = 0L
        var counted = 0L
        var speed = 0L
        put(PackageTask(offer, PackageTask.Step.DOWNLOADING))
        val progress: (Long, Long) -> Unit = { done, total ->
            job.ensureActive()
            val now = System.currentTimeMillis()
            if (told == 0L) {
                told = now
                counted = done
            } else if (now - told >= 500) {
                speed = (done - counted) * 1000 / (now - told)
                told = now
                counted = done
                put(PackageTask(offer, PackageTask.Step.DOWNLOADING, done, total, speed))
            }
        }
        val check = offer.sha256
        if (check != null) packages.fetchChecked(listOf(address) + offer.alternates.orEmpty(), offer.size, check, archive, progress)
        else packages.fetch(address, archive, progress)
        put(PackageTask(offer, PackageTask.Step.UNPACKING))
        if (offer.type == null) {
            unpacking.withLock { packages.addDriver(Uri.fromFile(archive), offer.desc) }
            done(offer, folder)
            return
        }
        val unpacked = unpacking.withLock {
            job.ensureActive()
            packages.unpack(Uri.parse(archive.absolutePath), File(folder, "files"), offer)
        }
        archive.delete()
        if (unpacked.outside.isNotEmpty()) put(PackageTask(offer, PackageTask.Step.ASKING, asking = unpacked))
        else finish(packages, offer, unpacked, folder)
    }

    private fun finish(packages: Packages, offer: ContentProfile, unpacked: Packages.Unpacked, folder: File) {
        packages.install(unpacked)
        done(offer, folder)
    }

    /** Whether a package of this list entry is in the system: by the address it came from, or by name and number. */
    private fun alreadyInstalled(app: Context, offer: ContentProfile): Boolean {
        val contents = com.orion.emu.contents.ContentsManager(app).apply { syncContents() }
        return contents.getProfiles(offer.type).orEmpty().any {
            it.remoteUrl == null &&
                (if (it.sourceUrl != null) it.sourceUrl == offer.remoteUrl else it.verName.equals(offer.verName, ignoreCase = true) && it.verCode == offer.verCode)
        }
    }

    private fun done(offer: ContentProfile, folder: File) {
        FileUtils.delete(folder)
        forget(offer.remoteUrl)
        installs.update { it + 1 }
        words.tryEmit("${offer.verName} was added")
    }

    fun startDriver(context: Context, driver: DriverOffer) = start(context, ContentProfile().also {
        it.verName = driver.name
        it.remoteUrl = driver.address
        it.desc = driver.stamp
    })

    /** The yes to a package that asked. */
    fun accept(context: Context, address: String) {
        val task = tasks.value[address] ?: return
        val unpacked = task.asking ?: return
        put(PackageTask(task.offer, PackageTask.Step.UNPACKING))
        scope.launch {
            try {
                finish(Packages(context), task.offer, unpacked, unpacked.folder.parentFile!!)
            } catch (e: Exception) {
                Log.e(TAG, "Could not install ${task.offer.verName}", e)
                FileUtils.delete(unpacked.folder.parentFile)
                put(PackageTask(task.offer, PackageTask.Step.FAILED, problem = e.message ?: "That did not work"))
            }
        }
    }

    /** Stops a download, or clears one that failed or was not wanted. Unpacking is left to finish. */
    @Synchronized
    fun cancel(address: String) {
        val task = tasks.value[address] ?: return
        when (task.step) {
            PackageTask.Step.WAITING, PackageTask.Step.DOWNLOADING -> {
                jobs.remove(address)?.cancel()
                forget(address)
            }
            PackageTask.Step.ASKING -> {
                scope.launch { FileUtils.delete(task.asking?.folder?.parentFile) }
                forget(address)
            }
            PackageTask.Step.FAILED -> forget(address)
            PackageTask.Step.UNPACKING -> {}
        }
    }

    private fun put(task: PackageTask) = tasks.update { it + (task.address to task) }

    private fun forget(address: String) = tasks.update { it - address }
}
