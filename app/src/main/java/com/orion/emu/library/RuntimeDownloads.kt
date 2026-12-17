package com.orion.emu.library

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.orion.emu.container.ContainerManager
import com.orion.emu.services.NotificationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The runtimes being brought in for one container: where it is, or how it ended. */
data class RuntimeJob(
    val containerId: Int,
    /** The game whose settings the player came from, to go back to them. */
    val gameId: String?,
    val names: List<String>,
    val at: Int = 0,
    val done: Long = 0,
    /** 0 while the server has not said. */
    val total: Long = 0,
    val step: Step = Step.DOWNLOADING,
    val problem: String? = null,
) {
    /** READY: all is here and the install session can start. */
    enum class Step { DOWNLOADING, READY, FAILED, STOPPED }

    val running get() = step == Step.DOWNLOADING
    val label get() = "Downloading ${names.getOrElse(at) { "" }} (${at + 1} of ${names.size})"
    val fraction get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * Downloads runtimes whatever screen is open, or even when the app is not: the dialog only shows how far it is. When
 * all is here the player is asked to come back, and the install session starts from the library.
 */
object RuntimeDownloads {
    private const val TAG = "RuntimeDownloads"
    private const val RESULT_ID = 104

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null
    private val current = MutableStateFlow<RuntimeJob?>(null)
    val state: StateFlow<RuntimeJob?> = current.asStateFlow()

    /** True while a screen of the app is shown to the player, who then needs no notice. */
    @Volatile
    var watching = false

    /** Whether files of [containerId] are on their way or waiting for the install session, and must not be cleaned away. */
    fun holds(containerId: Int) = current.value?.let { it.containerId == containerId && (it.running || it.step == RuntimeJob.Step.READY) } == true

    @Synchronized
    fun start(context: Context, containerId: Int, gameId: String?, runtimes: List<WindowsRuntime>): Boolean {
        if (current.value?.running == true || runtimes.isEmpty()) return false
        val app = context.applicationContext
        current.value = RuntimeJob(containerId, gameId, runtimes.map { it.name })
        work = scope.launch {
            try {
                bring(app, containerId, runtimes, coroutineContext[Job])
            } catch (e: CancellationException) {
                current.update { it?.copy(step = RuntimeJob.Step.STOPPED, problem = "Stopped. Nothing was installed.") }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Could not bring in the runtimes", e)
                fail(app, "That did not work")
            }
        }
        RuntimeDownloadService.start(app)
        return true
    }

    private fun bring(app: Context, containerId: Int, runtimes: List<WindowsRuntime>, job: Job?) {
        val container = ContainerManager(app).getContainerById(containerId) ?: return fail(app, "The container is gone")
        for ((at, runtime) in runtimes.withIndex()) {
            current.update { it?.copy(at = at, done = 0, total = 0) }
            var told = 0L
            val error = Runtimes.fetch(app, container, runtime) { done, total ->
                job?.ensureActive()
                val now = System.currentTimeMillis()
                if (now - told >= 250) {
                    told = now
                    current.update { it?.copy(done = done, total = total) }
                }
            }
            if (error != null) return fail(app, error)
        }
        Runtimes.script(app, container, runtimes)
        current.update { it?.copy(step = RuntimeJob.Step.READY, done = it.total) }
        if (!watching) tell(app, "Ready to install", "${runtimes.joinToString { it.name }} downloaded. Open Orion to install.")
    }

    private fun fail(app: Context, why: String) {
        current.update { it?.copy(step = RuntimeJob.Step.FAILED, problem = why) }
        if (!watching) tell(app, "Runtimes were not added", why)
    }

    fun cancel() {
        work?.cancel()
    }

    /** The player has seen how it ended, or the install session has taken over. */
    @Synchronized
    fun consume(context: Context) {
        if (current.value?.running == true) return
        current.value = null
        runCatching { NotificationManagerCompat.from(context).cancel(RESULT_ID) }
    }

    /** What the player is told while the app is not on the screen. */
    private fun tell(app: Context, title: String, text: String) {
        NotificationService.createChannel(app)
        val open = PendingIntent.getActivity(app, 0, app.packageManager.getLaunchIntentForPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(app, NotificationService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(com.orion.emu.i18n.Tr.t(title)).setContentText(com.orion.emu.i18n.Tr.t(text))
            .setContentIntent(open).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        // without the permission the notice is simply not shown
        runCatching { NotificationManagerCompat.from(app).notify(RESULT_ID, notice) }
    }
}

/** Keeps the phone and the app awake while [RuntimeDownloads] works, and shows how far it is. */
class RuntimeDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        startForeground(ID, notification(RuntimeDownloads.state.value))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:runtimes").apply { acquire(LIMIT_MS) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orion:runtimes").apply { acquire() }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val now = RuntimeDownloads.state.value
                if (now?.running != true) break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@RuntimeDownloadService).notify(ID, notification(now)) }
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }

    private fun notification(job: RuntimeJob?): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val percent = job?.takeIf { it.total > 0 }?.let { (it.fraction * 100).toInt() }
        return NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(com.orion.emu.i18n.Tr.t(job?.names?.getOrNull(job.at) ?: "Windows runtimes"))
            .setContentText(com.orion.emu.i18n.Tr.t(job?.let { "Downloading, ${it.at + 1} of ${it.names.size}" + (percent?.let { p -> " · $p%" } ?: "") } ?: "Preparing"))
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val ID = 103
        private const val LIMIT_MS = 2L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, RuntimeDownloadService::class.java))
        }
    }
}
